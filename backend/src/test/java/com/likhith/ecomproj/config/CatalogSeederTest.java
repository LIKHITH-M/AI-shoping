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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CatalogSeederTest {

    @Mock
    private CategoryRepo categoryRepo;

    @Mock
    private ProductRepo productRepo;

    @Mock
    private ProductService productService;

    @Mock
    private ProductSearchProjectionService projectionService;

    @Mock
    private EmbeddingService embeddingService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private CatalogSeeder catalogSeeder;

    private List<Category> savedCategories;
    private List<Product> savedProducts;

    @BeforeEach
    void setUp() {
        savedCategories = new ArrayList<>();
        savedProducts = new ArrayList<>();
    }

    @Test
    void seedsFiveCategoriesAndTwentyFiveProductsWithImagesIdempotently() throws Exception {
        AtomicInteger idSeq = new AtomicInteger(1);

        when(categoryRepo.findAll()).thenAnswer(inv -> new ArrayList<>(savedCategories));
        when(categoryRepo.save(any(Category.class))).thenAnswer(inv -> {
            Category c = inv.getArgument(0);
            c.setId(savedCategories.size() + 1);
            savedCategories.add(c);
            return c;
        });

        when(productRepo.findAll()).thenAnswer(inv -> new ArrayList<>(savedProducts));
        when(productService.addProduct(any(ProductPayloadDTO.class), any(MultipartFile.class)))
                .thenAnswer(inv -> {
                    ProductPayloadDTO payload = inv.getArgument(0);
                    MultipartFile file = inv.getArgument(1);
                    assertNotNull(file, "Every seed product must include a bundled image");
                    assertFalse(file.isEmpty(), "Seed image must not be empty");
                    assertNotNull(file.getContentType());

                    int newId = idSeq.getAndIncrement();
                    Product p = payload.toProductEntity();
                    p.setId(newId);
                    savedProducts.add(p);

                    ProductDetailDTO dto = new ProductDetailDTO();
                    dto.setId(newId);
                    dto.setName(payload.getName());
                    dto.setCategory(payload.getCategory());
                    dto.setAvailable(true);
                    return dto;
                });

        catalogSeeder.run(new DefaultApplicationArguments());

        assertEquals(5, savedCategories.size());
        assertEquals(25, savedProducts.size());
        verify(productService, times(25)).addProduct(any(ProductPayloadDTO.class), any(MultipartFile.class));
        verify(projectionService, times(25)).upsertProjection(any(Product.class), any());

        // Second run must be completely idempotent
        catalogSeeder.run(new DefaultApplicationArguments());
        assertEquals(5, savedCategories.size());
        assertEquals(25, savedProducts.size());
        verify(productService, times(25)).addProduct(any(ProductPayloadDTO.class), any(MultipartFile.class));
    }
}
