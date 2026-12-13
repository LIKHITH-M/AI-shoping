package com.likhith.ecomproj.service;

import com.likhith.ecomproj.config.SeaweedFsProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Self-hosted S3-compatible SeaweedFS storage service for product images and media assets.
 * Enforces upload size limits, MIME allowlisting, dangerous payload rejection, and SHA-256 integrity.
 */
@Service
@Slf4j
public class SeaweedFsStorageService implements MediaStorageService {

    private final SeaweedFsProperties properties;
    private volatile S3Client s3Client;
    private volatile boolean bucketVerified = false;

    @Autowired
    public SeaweedFsStorageService(SeaweedFsProperties properties) {
        this.properties = properties;
    }

    /** Package-private constructor for unit testing with mocked S3Client. */
    SeaweedFsStorageService(SeaweedFsProperties properties, S3Client s3Client) {
        this.properties = properties;
        this.s3Client = s3Client;
        this.bucketVerified = true;
    }

    @Override
    public boolean isEnabled() {
        return properties.isEnabled();
    }

    private S3Client client() {
        if (s3Client == null) {
            synchronized (this) {
                if (s3Client == null) {
                    s3Client = S3Client.builder()
                            .endpointOverride(URI.create(properties.getEndpoint()))
                            .region(Region.of(properties.getRegion()))
                            .credentialsProvider(StaticCredentialsProvider.create(
                                    AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey())))
                            .serviceConfiguration(S3Configuration.builder()
                                    .pathStyleAccessEnabled(true)
                                    .build())
                            .build();
                }
            }
        }
        return s3Client;
    }

    private void ensureBucketExists() {
        if (bucketVerified) {
            return;
        }
        synchronized (this) {
            if (bucketVerified) {
                return;
            }
            try {
                client().headBucket(HeadBucketRequest.builder().bucket(properties.getBucket()).build());
            } catch (NoSuchBucketException e) {
                client().createBucket(CreateBucketRequest.builder().bucket(properties.getBucket()).build());
                log.info("Created SeaweedFS bucket: {}", properties.getBucket());
            }
            bucketVerified = true;
        }
    }

    @Override
    public StoredObject uploadProductImage(int productId, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded image file cannot be empty");
        }
        return uploadProductImageBytes(
                productId,
                file.getOriginalFilename(),
                file.getContentType(),
                file.getBytes()
        );
    }

    @Override
    public StoredObject uploadProductImageBytes(int productId, String fileName, String contentType, byte[] bytes) {
        validateImageUpload(fileName, contentType, bytes);
        if (!properties.isEnabled()) {
            throw new IllegalStateException("SeaweedFS storage is disabled");
        }

        ensureBucketExists();

        String normalizedContentType = normalizeContentType(contentType, fileName);
        String ext = extensionForContentType(normalizedContentType);
        String sanitizedName = sanitizeFileName(fileName, ext);
        String objectKey = String.format("products/%d/%s.%s", productId, UUID.randomUUID(), ext);
        String sha256 = sha256Hex(bytes);

        PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(objectKey)
                .contentType(normalizedContentType)
                .contentLength((long) bytes.length)
                .metadata(Map.of("product-id", String.valueOf(productId), "sha256", sha256))
                .build();

        client().putObject(putRequest, RequestBody.fromBytes(bytes));
        log.info("Uploaded image to SeaweedFS: bucket={}, key={}, size={} bytes",
                properties.getBucket(), objectKey, bytes.length);

        return new StoredObject(objectKey, properties.getBucket(), sanitizedName, normalizedContentType, bytes.length, sha256);
    }

    @Override
    public RetrievedObject getObject(String objectKey) {
        if (!properties.isEnabled() || objectKey == null || objectKey.isBlank()) {
            return null;
        }
        try {
            ResponseBytes<GetObjectResponse> response = client().getObjectAsBytes(
                    GetObjectRequest.builder()
                            .bucket(properties.getBucket())
                            .key(objectKey)
                            .build()
            );
            String ct = response.response().contentType();
            return new RetrievedObject(response.asByteArray(), ct != null ? ct : "image/jpeg");
        } catch (NoSuchKeyException e) {
            return null;
        } catch (Exception e) {
            log.warn("Failed to retrieve object '{}' from SeaweedFS: {}", objectKey, e.getMessage());
            return null;
        }
    }

    @Override
    public void deleteObject(String objectKey) {
        if (!properties.isEnabled() || objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            client().deleteObject(DeleteObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(objectKey)
                    .build());
            log.info("Deleted SeaweedFS object: {}", objectKey);
        } catch (Exception e) {
            log.warn("Failed to delete SeaweedFS object '{}': {}", objectKey, e.getMessage());
        }
    }

    @Override
    public boolean objectExists(String objectKey) {
        if (!properties.isEnabled() || objectKey == null || objectKey.isBlank()) {
            return false;
        }
        try {
            client().headObject(HeadObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(objectKey)
                    .build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public List<String> listObjectKeys(String prefix) {
        if (!properties.isEnabled()) {
            return List.of();
        }
        try {
            ensureBucketExists();
            List<String> keys = new ArrayList<>();
            ListObjectsV2Request req = ListObjectsV2Request.builder()
                    .bucket(properties.getBucket())
                    .prefix(prefix != null ? prefix : "")
                    .build();
            for (ListObjectsV2Response page : client().listObjectsV2Paginator(req)) {
                page.contents().forEach(obj -> keys.add(obj.key()));
            }
            return keys;
        } catch (Exception e) {
            log.warn("Failed to list SeaweedFS keys with prefix '{}': {}", prefix, e.getMessage());
            return List.of();
        }
    }

    void validateImageUpload(String fileName, String contentType, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Image file cannot be empty");
        }
        if (bytes.length > properties.getMaxFileSizeBytes()) {
            throw new IllegalArgumentException("Image exceeds maximum allowed size of "
                    + (properties.getMaxFileSizeBytes() / (1024 * 1024)) + " MB");
        }
        String normalized = normalizeContentType(contentType, fileName);
        if (!properties.getAllowedContentTypes().contains(normalized)) {
            throw new IllegalArgumentException("Unsupported image content type: " + normalized
                    + ". Allowed types: " + properties.getAllowedContentTypes());
        }
        // Reject script/HTML/SVG/executable payloads disguised as images
        String headAscii = new String(bytes, 0, Math.min(bytes.length, 64), StandardCharsets.US_ASCII).trim().toLowerCase();
        if (headAscii.startsWith("<svg") || headAscii.startsWith("<html") || headAscii.startsWith("<!doctype")
                || headAscii.startsWith("#!") || (bytes.length >= 2 && bytes[0] == 'M' && bytes[1] == 'Z')) {
            throw new IllegalArgumentException("Invalid or potentially unsafe image payload rejected");
        }
    }

    private String normalizeContentType(String contentType, String fileName) {
        if (contentType != null && !contentType.isBlank()) {
            String lower = contentType.trim().toLowerCase(Locale.ROOT);
            if ("image/jpg".equals(lower)) {
                return "image/jpeg";
            }
            return lower;
        }
        if (fileName != null) {
            String lowerName = fileName.toLowerCase(Locale.ROOT);
            if (lowerName.endsWith(".png")) return "image/png";
            if (lowerName.endsWith(".webp")) return "image/webp";
            if (lowerName.endsWith(".gif")) return "image/gif";
        }
        return "image/jpeg";
    }

    private String extensionForContentType(String contentType) {
        return switch (contentType) {
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            default -> "jpg";
        };
    }

    private String sanitizeFileName(String fileName, String fallbackExt) {
        if (fileName == null || fileName.isBlank()) {
            return "product-image." + fallbackExt;
        }
        return fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            return "";
        }
    }
}
