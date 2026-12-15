package com.likhith.ecomproj.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.dto.ProductPayloadDTO;
import com.likhith.ecomproj.model.Category;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.CategoryRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import com.likhith.ecomproj.service.EmbeddingService;
import com.likhith.ecomproj.service.ProductSearchProjectionService;
import com.likhith.ecomproj.service.ProductService;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Idempotent startup catalog seeder that populates default categories and 25 products
 * (5 per category) with real bundled images, MongoDB attributes, and search projections.
 * Runs via {@link ProductService} so PostgreSQL, MongoDB, SeaweedFS, and Redis stay in sync.
 */
@Component
@Profile("!test")
@ConditionalOnProperty(name = "app.seed.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class CatalogSeeder implements ApplicationRunner {

    private static final String SEED_JSON_PATH = "seed/catalog-seed.json";
    private static final String SEED_IMAGES_DIR = "seed/images/";

    @Autowired
    private CategoryRepo categoryRepo;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private ProductService productService;

    @Autowired(required = false)
    private ProductSearchProjectionService projectionService;

    @Autowired(required = false)
    private EmbeddingService embeddingService;

    @Autowired
    private ObjectMapper objectMapper;

    @Override
    public void run(ApplicationArguments args) {
        SeedCatalog seed = loadSeedCatalog();
        if (seed == null) {
            return;
        }

        ensureCategories(seed.getCategories());
        List<Integer> seededProductIds = seedMissingProducts(seed.getProducts());

        if (!seededProductIds.isEmpty()) {
            log.info("CatalogSeeder: Seeded {} new products across {} categories",
                    seededProductIds.size(), seed.getCategories().size());
            triggerAsyncEmbeddings(seededProductIds);
        } else {
            log.info("CatalogSeeder: All {} seed products already present — skipping", seed.getProducts().size());
        }
    }

    private SeedCatalog loadSeedCatalog() {
        ClassPathResource resource = new ClassPathResource(SEED_JSON_PATH);
        if (!resource.exists()) {
            log.warn("CatalogSeeder: Seed file '{}' not found on classpath; skipping", SEED_JSON_PATH);
            return null;
        }
        try (InputStream in = resource.getInputStream()) {
            return objectMapper.readValue(in, SeedCatalog.class);
        } catch (Exception e) {
            log.error("CatalogSeeder: Failed to parse '{}': {}", SEED_JSON_PATH, e.getMessage(), e);
            return null;
        }
    }

    private void ensureCategories(List<String> categories) {
        if (categories == null || categories.isEmpty()) {
            return;
        }
        Set<String> existing = new HashSet<>();
        for (Category c : categoryRepo.findAll()) {
            if (c.getName() != null) {
                existing.add(normalizeKey(c.getName()));
            }
        }

        int created = 0;
        for (String name : categories) {
            if (name == null || name.isBlank()) {
                continue;
            }
            if (!existing.contains(normalizeKey(name))) {
                Category cat = new Category();
                cat.setName(name.trim());
                categoryRepo.save(cat);
                existing.add(normalizeKey(name));
                created++;
            }
        }
        if (created > 0) {
            log.info("CatalogSeeder: Created {} categories", created);
        }
    }

    private List<Integer> seedMissingProducts(List<SeedProduct> products) {
        if (products == null || products.isEmpty()) {
            return List.of();
        }

        Set<String> existingProducts = new HashSet<>();
        for (Product p : productRepo.findAll()) {
            existingProducts.add(productKey(p.getCategory(), p.getName()));
        }

        List<Integer> createdIds = new ArrayList<>();
        for (SeedProduct item : products) {
            String key = productKey(item.getCategory(), item.getName());
            if (existingProducts.contains(key)) {
                continue;
            }
            try {
                ProductPayloadDTO payload = toPayload(item);
                MultipartFile imageFile = loadSeedImage(item.getImageFile());
                ProductDetailDTO created = productService.addProduct(payload, imageFile);
                existingProducts.add(key);
                createdIds.add(created.getId());

                if (projectionService != null) {
                    Product savedEntity = payload.toProductEntity();
                    savedEntity.setId(created.getId());
                    savedEntity.setAvailable(created.isAvailable());
                    projectionService.upsertProjection(savedEntity, item.getAttributes());
                }
            } catch (Exception e) {
                log.error("CatalogSeeder: Failed seeding product '{}': {}", item.getName(), e.getMessage(), e);
            }
        }
        return createdIds;
    }

    private ProductPayloadDTO toPayload(SeedProduct item) {
        ProductPayloadDTO payload = new ProductPayloadDTO();
        payload.setName(item.getName());
        payload.setBrand(item.getBrand());
        payload.setCategory(item.getCategory());
        payload.setPrice(item.getPrice());
        payload.setStockQuantity(item.getStockQuantity());
        payload.setAvailable(item.getStockQuantity() > 0);
        payload.setReleaseDate(parseDate(item.getReleaseDate()));
        payload.setDescription(item.getDescription());
        payload.setAttributes(item.getAttributes() != null ? new LinkedHashMap<>(item.getAttributes()) : new LinkedHashMap<>());
        payload.setMetadata(item.getMetadata() != null ? new LinkedHashMap<>(item.getMetadata()) : new LinkedHashMap<>());
        return payload;
    }

    private MultipartFile loadSeedImage(String imageFile) throws IOException {
        if (imageFile == null || imageFile.isBlank()) {
            return null;
        }
        ClassPathResource imgResource = new ClassPathResource(SEED_IMAGES_DIR + imageFile);
        if (!imgResource.exists()) {
            log.warn("CatalogSeeder: Seed image '{}' not found on classpath", imageFile);
            return null;
        }
        byte[] bytes;
        try (InputStream in = imgResource.getInputStream()) {
            bytes = in.readAllBytes();
        }
        String contentType = detectImageContentType(bytes, imageFile);
        return new SeedMultipartFile(imageFile, contentType, bytes);
    }

    private String detectImageContentType(byte[] bytes, String fileName) {
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 0x50
                && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "image/png";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I'
                && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes.length >= 3 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return "image/jpeg";
        }
        if (fileName.toLowerCase(Locale.ROOT).endsWith(".png")) {
            return "image/png";
        }
        if (fileName.toLowerCase(Locale.ROOT).endsWith(".webp")) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    private Date parseDate(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return new Date();
        }
        try {
            return new SimpleDateFormat("yyyy-MM-dd").parse(isoDate);
        } catch (ParseException e) {
            return new Date();
        }
    }

    private void triggerAsyncEmbeddings(List<Integer> productIds) {
        if (embeddingService == null || !embeddingService.isEmbeddingProviderReady()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                EmbeddingService.ReindexResult res = embeddingService.reindexBatch(productIds, false);
                log.info("CatalogSeeder: Async embedding complete (embedded={}, skipped={}, failed={})",
                        res.embedded(), res.skippedUnchanged(), res.failed());
            } catch (Exception e) {
                log.warn("CatalogSeeder: Async embedding generation failed (products remain usable): {}", e.getMessage());
            }
        });
    }

    private static String normalizeKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String productKey(String category, String name) {
        return normalizeKey(category) + "|" + normalizeKey(name);
    }

    @Data
    private static class SeedCatalog {
        private List<String> categories = new ArrayList<>();
        private List<SeedProduct> products = new ArrayList<>();
    }

    @Data
    private static class SeedProduct {
        private String name;
        private String brand;
        private String category;
        private BigDecimal price;
        private int stockQuantity;
        private String releaseDate;
        private String imageFile;
        private String description;
        private Map<String, Object> attributes = new LinkedHashMap<>();
        private Map<String, Object> metadata = new LinkedHashMap<>();
    }

    private record SeedMultipartFile(String filename, String contentType, byte[] bytes) implements MultipartFile {
        @Override
        public String getName() {
            return "imageFile";
        }

        @Override
        public String getOriginalFilename() {
            return filename;
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public boolean isEmpty() {
            return bytes == null || bytes.length == 0;
        }

        @Override
        public long getSize() {
            return bytes.length;
        }

        @Override
        public byte[] getBytes() {
            return bytes;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public void transferTo(Path dest) throws IOException {
            Files.write(dest, bytes);
        }

        @Override
        public void transferTo(java.io.File dest) throws IOException {
            Files.write(dest.toPath(), bytes);
        }
    }
}
