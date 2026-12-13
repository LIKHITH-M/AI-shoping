package com.likhith.ecomproj.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
@ConfigurationProperties(prefix = "app.storage.seaweedfs")
@Data
public class SeaweedFsProperties {

    private boolean enabled = false;
    private String endpoint = "http://localhost:8333";
    private String accessKey = "";
    private String secretKey = "";
    private String bucket = "ecom-product-media";
    private String region = "us-east-1";
    private long maxFileSizeBytes = 5 * 1024 * 1024; // 5 MB
    private List<String> allowedContentTypes = List.of(
            "image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif"
    );
}
