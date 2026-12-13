package com.likhith.ecomproj.service;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

public interface MediaStorageService {

    StoredObject uploadProductImage(int productId, MultipartFile file) throws IOException;

    StoredObject uploadProductImageBytes(int productId, String fileName, String contentType, byte[] bytes);

    RetrievedObject getObject(String objectKey);

    void deleteObject(String objectKey);

    boolean objectExists(String objectKey);

    List<String> listObjectKeys(String prefix);

    boolean isEnabled();

    record StoredObject(
            String objectKey,
            String bucket,
            String fileName,
            String contentType,
            long sizeBytes,
            String checksumSha256
    ) {}

    record RetrievedObject(
            byte[] bytes,
            String contentType
    ) {}
}
