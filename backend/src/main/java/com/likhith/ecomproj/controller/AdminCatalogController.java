package com.likhith.ecomproj.controller;

import com.likhith.ecomproj.service.CatalogMigrationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Admin endpoints for executing idempotent polyglot catalog migration and cross-DB reconciliation.
 */
@RestController
@RequestMapping("/api/admin/catalog")
public class AdminCatalogController {

    @Autowired
    private CatalogMigrationService migrationService;

    @PostMapping("/migrate")
    public ResponseEntity<CatalogMigrationService.MigrationReport> migrateCatalog(
            @RequestParam(defaultValue = "false") boolean purgeLegacyImages) {
        return ResponseEntity.ok(migrationService.migrateLegacyProducts(purgeLegacyImages));
    }

    @PostMapping("/reconcile")
    public ResponseEntity<CatalogMigrationService.ReconciliationReport> reconcileCatalog(
            @RequestParam(defaultValue = "true") boolean repairMissingDocs,
            @RequestParam(defaultValue = "false") boolean deleteOrphanedObjects) {
        return ResponseEntity.ok(migrationService.reconcileCatalog(repairMissingDocs, deleteOrphanedObjects));
    }
}
