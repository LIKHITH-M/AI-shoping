package com.likhith.ecomproj.controller;

import com.likhith.ecomproj.dto.HybridSearchRequest;
import com.likhith.ecomproj.dto.HybridSearchResultDTO;
import com.likhith.ecomproj.service.EmbeddingService;
import com.likhith.ecomproj.service.HybridSearchService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api")
public class SearchController {

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private EmbeddingService embeddingService;

    @GetMapping("/products/hybrid-search")
    public ResponseEntity<List<HybridSearchResultDTO>> hybridSearchGet(
            @RequestParam(defaultValue = "") String query,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String brand,
            @RequestParam(required = false) BigDecimal minPrice,
            @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(defaultValue = "true") boolean onlyAvailable,
            @RequestParam(defaultValue = "10") int limit) {

        HybridSearchRequest req = new HybridSearchRequest();
        req.setQuery(query);
        req.setCategory(category);
        req.setBrand(brand);
        req.setMinPrice(minPrice);
        req.setMaxPrice(maxPrice);
        req.setOnlyAvailable(onlyAvailable);
        req.setLimit(limit);
        return ResponseEntity.ok(hybridSearchService.search(req, currentUsernameOrNull()));
    }

    @PostMapping("/products/hybrid-search")
    public ResponseEntity<List<HybridSearchResultDTO>> hybridSearchPost(@RequestBody HybridSearchRequest req) {
        return ResponseEntity.ok(hybridSearchService.search(req, currentUsernameOrNull()));
    }

    @PostMapping("/admin/embeddings/reindex")
    public ResponseEntity<EmbeddingService.ReindexResult> reindexEmbeddings(
            @RequestParam(defaultValue = "false") boolean force) {
        return ResponseEntity.ok(embeddingService.fullReindex(force));
    }

    private String currentUsernameOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            return null;
        }
        return auth.getName();
    }
}
