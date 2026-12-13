package com.likhith.ecomproj.service;

import com.likhith.ecomproj.config.SeaweedFsProperties;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.dto.ProductPayloadDTO;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.MongoOutboxEvent;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.OutboxEventRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import com.likhith.ecomproj.repo.mongo.MongoOutboxRepo;
import com.likhith.ecomproj.repo.mongo.ProductCatalogRepo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PolyglotCatalogAndMediaTest {

    private SeaweedFsProperties props;
    private S3Client s3Client;
    private SeaweedFsStorageService storageService;

    private ProductRepo productRepo;
    private OutboxEventRepo outboxEventRepo;
    private ProductCatalogRepo productCatalogRepo;
    private MongoOutboxRepo mongoOutboxRepo;
    private CatalogDocumentService catalogDocumentService;
    private ProductService productService;
    private CatalogMigrationService migrationService;

    private final Map<Integer, Product> pgStore = new HashMap<>();
    private final Map<Integer, ProductCatalogDocument> mongoStore = new HashMap<>();
    private final Map<String, byte[]> s3Store = new HashMap<>();
    private int idSeq = 1;

    @BeforeEach
    void setUp() {
        pgStore.clear();
        mongoStore.clear();
        s3Store.clear();
        idSeq = 1;

        props = new SeaweedFsProperties();
        props.setEnabled(true);
        props.setBucket("ecom-test-bucket");
        props.setMaxFileSizeBytes(1024 * 1024);

        s3Client = mock(S3Client.class);
        when(s3Client.headBucket(any(HeadBucketRequest.class)))
                .thenReturn(HeadBucketResponse.builder().build());
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenAnswer(inv -> {
                    PutObjectRequest req = inv.getArgument(0);
                    RequestBody body = inv.getArgument(1);
                    byte[] bytes = body.contentStreamProvider().newStream().readAllBytes();
                    s3Store.put(req.key(), bytes);
                    return PutObjectResponse.builder().build();
                });
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenAnswer(inv -> {
                    HeadObjectRequest req = inv.getArgument(0);
                    if (!s3Store.containsKey(req.key())) {
                        throw NoSuchKeyException.builder().message("Missing").build();
                    }
                    return HeadObjectResponse.builder().build();
                });
        when(s3Client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenAnswer(inv -> {
                    GetObjectRequest req = inv.getArgument(0);
                    byte[] bytes = s3Store.get(req.key());
                    if (bytes == null) {
                        throw NoSuchKeyException.builder().message("Missing").build();
                    }
                    return ResponseBytes.fromByteArray(
                            GetObjectResponse.builder().contentType("image/png").build(), bytes);
                });
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenAnswer(inv -> {
                    DeleteObjectRequest req = inv.getArgument(0);
                    s3Store.remove(req.key());
                    return DeleteObjectResponse.builder().build();
                });

        storageService = new SeaweedFsStorageService(props, s3Client);

        productRepo = mock(ProductRepo.class);
        when(productRepo.save(any(Product.class))).thenAnswer(inv -> {
            Product p = inv.getArgument(0);
            if (p.getId() == 0) {
                p.setId(idSeq++);
            }
            pgStore.put(p.getId(), p);
            return p;
        });
        when(productRepo.findById(anyInt())).thenAnswer(inv -> Optional.ofNullable(pgStore.get(inv.getArgument(0))));
        when(productRepo.findAll()).thenAnswer(inv -> new ArrayList<>(pgStore.values()));
        doAnswer(inv -> {
            pgStore.remove((Integer) inv.getArgument(0));
            return null;
        }).when(productRepo).deleteById(anyInt());

        outboxEventRepo = mock(OutboxEventRepo.class);

        productCatalogRepo = mock(ProductCatalogRepo.class);
        when(productCatalogRepo.findByProductId(anyInt()))
                .thenAnswer(inv -> Optional.ofNullable(mongoStore.get(inv.getArgument(0))));
        when(productCatalogRepo.save(any(ProductCatalogDocument.class))).thenAnswer(inv -> {
            ProductCatalogDocument doc = inv.getArgument(0);
            if (doc.getId() == null) {
                doc.setId("mongo_" + doc.getProductId());
            }
            mongoStore.put(doc.getProductId(), doc);
            return doc;
        });
        when(productCatalogRepo.findAll()).thenAnswer(inv -> new ArrayList<>(mongoStore.values()));
        doAnswer(inv -> {
            mongoStore.remove((Integer) inv.getArgument(0));
            return null;
        }).when(productCatalogRepo).deleteByProductId(anyInt());

        mongoOutboxRepo = mock(MongoOutboxRepo.class);

        catalogDocumentService = new CatalogDocumentService();
        ReflectionTestUtils.setField(catalogDocumentService, "productCatalogRepo", productCatalogRepo);
        ReflectionTestUtils.setField(catalogDocumentService, "mongoOutboxRepo", mongoOutboxRepo);
        ReflectionTestUtils.setField(catalogDocumentService, "objectMapper", new ObjectMapper());

        productService = new ProductService();
        ReflectionTestUtils.setField(productService, "repo", productRepo);
        ReflectionTestUtils.setField(productService, "catalogDocumentService", catalogDocumentService);
        ReflectionTestUtils.setField(productService, "mediaStorageService", storageService);
        ReflectionTestUtils.setField(productService, "outboxEventRepo", outboxEventRepo);
        ReflectionTestUtils.setField(productService, "objectMapper", new ObjectMapper());

        migrationService = new CatalogMigrationService();
        ReflectionTestUtils.setField(migrationService, "productRepo", productRepo);
        ReflectionTestUtils.setField(migrationService, "catalogDocumentService", catalogDocumentService);
        ReflectionTestUtils.setField(migrationService, "mediaStorageService", storageService);
    }

    @Test
    @DisplayName("SeaweedFS: Rejects SVG XSS payloads, unsupported MIME types, and oversized files")
    void testImageUploadSecurityValidation() {
        MockMultipartFile svgFile = new MockMultipartFile(
                "imageFile", "evil.png", "image/png",
                "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> storageService.uploadProductImage(1, svgFile));

        MockMultipartFile exeMime = new MockMultipartFile(
                "imageFile", "app.exe", "application/octet-stream", new byte[]{1, 2, 3, 4});
        assertThrows(IllegalArgumentException.class, () -> storageService.uploadProductImage(1, exeMime));

        byte[] oversized = new byte[2 * 1024 * 1024];
        MockMultipartFile tooBig = new MockMultipartFile("imageFile", "big.jpg", "image/jpeg", oversized);
        assertThrows(IllegalArgumentException.class, () -> storageService.uploadProductImage(1, tooBig));
    }

    @Test
    @DisplayName("Polyglot: Laptop & Clothing products store flexible attributes in MongoDB and images in SeaweedFS without SQL BLOB")
    void testCreateUpdateDeletePolyglotProduct() throws Exception {
        byte[] pngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3, 4};
        MockMultipartFile laptopImg = new MockMultipartFile("imageFile", "thinkpad.png", "image/png", pngHeader);

        ProductPayloadDTO laptopPayload = new ProductPayloadDTO();
        laptopPayload.setName("ThinkPad E14");
        laptopPayload.setBrand("Lenovo");
        laptopPayload.setCategory("Laptop");
        laptopPayload.setDescription("Business programming laptop");
        laptopPayload.setPrice(new BigDecimal("58000.00"));
        laptopPayload.setStockQuantity(12);
        laptopPayload.setAttributes(Map.of(
                "Processor", "Ryzen 7 7730U",
                "RAM", "16GB",
                "Storage", "512GB NVMe",
                "Display Size", "14 inch"
        ));

        ProductDetailDTO created = productService.addProduct(laptopPayload, laptopImg);
        assertEquals(1, created.getId());
        assertEquals("16GB", created.getAttributes().get("RAM"));
        assertEquals(1, s3Store.size(), "Image must be stored in SeaweedFS");
        assertNull(pgStore.get(1).getImageData(), "SQL imageData BLOB must stay null when SeaweedFS is active");
        verify(outboxEventRepo, times(1)).save(any());
        verify(mongoOutboxRepo, times(1)).save(any(MongoOutboxEvent.class));

        // Replace image -> old SeaweedFS object must be deleted to prevent orphaned objects
        String firstObjectKey = s3Store.keySet().iterator().next();
        MockMultipartFile replacementImg = new MockMultipartFile("imageFile", "thinkpad-v2.png", "image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 9, 9});
        laptopPayload.setPrice(new BigDecimal("56500.00"));
        productService.updateProduct(1, laptopPayload, replacementImg);

        assertEquals(1, s3Store.size(), "Only the new object should remain in SeaweedFS");
        assertFalse(s3Store.containsKey(firstObjectKey), "Old replaced SeaweedFS object must be deleted");

        // Retrieve image via ProductService
        MediaStorageService.RetrievedObject fetched = productService.getProductImage(1);
        assertNotNull(fetched);
        assertEquals("image/png", fetched.contentType());

        // Delete product -> cleans PG, MongoDB, and SeaweedFS
        productService.deleteProduct(1);
        assertTrue(pgStore.isEmpty());
        assertTrue(mongoStore.isEmpty());
        assertTrue(s3Store.isEmpty());
    }

    @Test
    @DisplayName("Migration & Reconciliation: Moves legacy SQL imageData to SeaweedFS + MongoDB and clears verified blobs")
    void testLegacyMigrationAndReconciliation() {
        Product legacy = new Product();
        legacy.setId(10);
        legacy.setName("Classic Cotton Shirt");
        legacy.setBrand("FabIndia");
        legacy.setCategory("Clothing");
        legacy.setDescription("Breathable cotton shirt");
        legacy.setPrice(new BigDecimal("1499.00"));
        legacy.setStockQuantity(30);
        legacy.setAvailable(true);
        legacy.setImageName("shirt.png");
        legacy.setImageType("image/png");
        legacy.setImageData(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 5, 6, 7, 8});
        pgStore.put(10, legacy);

        CatalogMigrationService.MigrationReport report = migrationService.migrateLegacyProducts(true);
        assertEquals(1, report.totalProducts());
        assertEquals(1, report.documentsUpserted());
        assertEquals(1, report.imagesMigrated());
        assertEquals(1, report.legacyBlobsCleared());
        assertTrue(report.errors().isEmpty());

        assertNull(pgStore.get(10).getImageData(), "Legacy SQL BLOB cleared after SeaweedFS verification");
        assertTrue(mongoStore.containsKey(10), "MongoDB document created");
        assertEquals(1, s3Store.size(), "Image migrated to SeaweedFS");

        // Simulate drift: delete Mongo doc and verify reconciliation repairs it
        mongoStore.remove(10);
        CatalogMigrationService.ReconciliationReport recReport = migrationService.reconcileCatalog(true, false);
        assertEquals(1, recReport.missingMongoDocsRepaired());
        assertTrue(mongoStore.containsKey(10));
    }
}
