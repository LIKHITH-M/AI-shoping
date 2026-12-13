package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.ProductRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Provides idempotent legacy-to-polyglot migration (SQL BLOBs -> SeaweedFS + MongoDB)
 * and cross-database reconciliation across PostgreSQL, MongoDB, and SeaweedFS.
 */
@Service
@Slf4j
public class CatalogMigrationService {

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired(required = false)
    private MediaStorageService mediaStorageService;

    public record MigrationReport(
            int totalProducts,
            int documentsUpserted,
            int imagesMigrated,
            int legacyBlobsCleared,
            List<String> errors
    ) {}

    public record ReconciliationReport(
            int postgresProducts,
            int mongoDocuments,
            int missingMongoDocsRepaired,
            int orphanedSeaweedObjectsDeleted,
            int missingMediaAlerts,
            List<String> details
    ) {}

    /**
     * Migrates existing SQL products (descriptions + binary imageData) to MongoDB and SeaweedFS.
     * Legacy imageData bytes are only cleared when purgeLegacyImageBytes=true AND SeaweedFS verification succeeds.
     */
    @Transactional
    public MigrationReport migrateLegacyProducts(boolean purgeLegacyImageBytes) {
        List<Product> products = productRepo.findAll();
        int docsUpserted = 0;
        int imagesMigrated = 0;
        int blobsCleared = 0;
        List<String> errors = new ArrayList<>();

        for (Product product : products) {
            try {
                ProductCatalogDocument.MediaAsset migratedAsset = null;
                boolean alreadyHasMedia = catalogDocumentService != null && catalogDocumentService.isEnabled()
                        && catalogDocumentService.findByProductId(product.getId())
                                .map(d -> d.getMedia() != null && !d.getMedia().isEmpty())
                                .orElse(false);

                if (product.getImageData() != null && product.getImageData().length > 0
                        && mediaStorageService != null && mediaStorageService.isEnabled() && !alreadyHasMedia) {

                    MediaStorageService.StoredObject stored = mediaStorageService.uploadProductImageBytes(
                            product.getId(),
                            product.getImageName(),
                            product.getImageType(),
                            product.getImageData()
                    );

                    if (!mediaStorageService.objectExists(stored.objectKey())) {
                        throw new IllegalStateException("SeaweedFS verification failed for key " + stored.objectKey());
                    }

                    migratedAsset = new ProductCatalogDocument.MediaAsset(
                            stored.objectKey(),
                            stored.bucket(),
                            stored.fileName(),
                            stored.contentType(),
                            stored.sizeBytes(),
                            stored.checksumSha256(),
                            true,
                            new Date()
                    );
                    imagesMigrated++;
                }

                if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
                    catalogDocumentService.upsertProductDocument(
                            product,
                            product.getDescription(),
                            null,
                            null,
                            migratedAsset,
                            false,
                            "PRODUCT_MIGRATED"
                    );
                    docsUpserted++;
                }

                if (purgeLegacyImageBytes && product.getImageData() != null && product.getImageData().length > 0) {
                    boolean canClear = alreadyHasMedia || migratedAsset != null;
                    if (canClear) {
                        product.setImageData(null);
                        productRepo.save(product);
                        blobsCleared++;
                    }
                }
            } catch (Exception e) {
                String msg = "Product ID " + product.getId() + ": " + e.getMessage();
                errors.add(msg);
                log.error("Migration error for {}: {}", product.getId(), e.getMessage());
            }
        }

        return new MigrationReport(products.size(), docsUpserted, imagesMigrated, blobsCleared, errors);
    }

    /**
     * Reconciles PostgreSQL products, MongoDB product_catalog docs, and SeaweedFS media objects.
     */
    public ReconciliationReport reconcileCatalog(boolean repairMissingDocs, boolean deleteOrphanedObjects) {
        List<Product> pgProducts = productRepo.findAll();
        Set<Integer> pgIds = pgProducts.stream().map(Product::getId).collect(Collectors.toSet());

        List<ProductCatalogDocument> mongoDocs = (catalogDocumentService != null && catalogDocumentService.isEnabled())
                ? catalogDocumentService.findAllDocuments()
                : List.of();
        Map<Integer, ProductCatalogDocument> mongoByProductId = mongoDocs.stream()
                .filter(d -> d.getProductId() != null)
                .collect(Collectors.toMap(ProductCatalogDocument::getProductId, d -> d, (a, b) -> a));

        int repairedDocs = 0;
        int missingMediaAlerts = 0;
        int deletedOrphans = 0;
        List<String> details = new ArrayList<>();

        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            for (Product pg : pgProducts) {
                ProductCatalogDocument doc = mongoByProductId.get(pg.getId());
                if (doc == null) {
                    details.add("Missing MongoDB document for productId=" + pg.getId());
                    if (repairMissingDocs) {
                        catalogDocumentService.upsertProductDocument(
                                pg, pg.getDescription(), null, null, null, false, "PRODUCT_RECONCILED");
                        repairedDocs++;
                    }
                } else if (mediaStorageService != null && mediaStorageService.isEnabled() && doc.getMedia() != null) {
                    for (ProductCatalogDocument.MediaAsset asset : doc.getMedia()) {
                        if (!mediaStorageService.objectExists(asset.getObjectKey())) {
                            missingMediaAlerts++;
                            details.add("Missing SeaweedFS object " + asset.getObjectKey() + " for productId=" + pg.getId());
                        }
                    }
                }
            }

            // Remove Mongo docs for deleted PostgreSQL products
            for (ProductCatalogDocument doc : mongoDocs) {
                if (doc.getProductId() != null && !pgIds.contains(doc.getProductId())) {
                    details.add("Orphaned MongoDB doc for deleted productId=" + doc.getProductId());
                    if (repairMissingDocs) {
                        catalogDocumentService.deleteByProductId(doc.getProductId());
                    }
                }
            }
        }

        if (mediaStorageService != null && mediaStorageService.isEnabled()) {
            Set<String> referencedKeys = mongoDocs.stream()
                    .filter(d -> d.getProductId() != null && pgIds.contains(d.getProductId()))
                    .filter(d -> d.getMedia() != null)
                    .flatMap(d -> d.getMedia().stream())
                    .map(ProductCatalogDocument.MediaAsset::getObjectKey)
                    .collect(Collectors.toSet());

            for (String key : mediaStorageService.listObjectKeys("products/")) {
                if (!referencedKeys.contains(key)) {
                    details.add("Orphaned SeaweedFS object key=" + key);
                    if (deleteOrphanedObjects) {
                        mediaStorageService.deleteObject(key);
                        deletedOrphans++;
                    }
                }
            }
        }

        return new ReconciliationReport(
                pgProducts.size(),
                mongoDocs.size(),
                repairedDocs,
                deletedOrphans,
                missingMediaAlerts,
                details
        );
    }
}
