package com.likhith.ecomproj.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;

/**
 * Applies PostgreSQL-specific polyglot extensions and tables (pgvector, FTS GIN index,
 * customer preference profiles) when running against PostgreSQL. Skips cleanly on H2.
 */
@Component
@Slf4j
public class PostgresPolyglotInitializer {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void initializePostgresPolyglotSchema() {
        try (Connection conn = dataSource.getConnection()) {
            String productName = conn.getMetaData().getDatabaseProductName();
            if (productName == null || !productName.toLowerCase().contains("postgresql")) {
                log.debug("Skipping PostgreSQL pgvector schema initialization on database '{}'", productName);
                return;
            }

            ClassPathResource resource = new ClassPathResource("db/postgres/schema.sql");
            String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : sql.split(";")) {
                // Strip leading/inline SQL comment lines so statements preceded by "-- ..." headers execute.
                String cleaned = java.util.Arrays.stream(statement.split("\\R"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(java.util.stream.Collectors.joining("\n"))
                        .trim();
                if (!cleaned.isEmpty()) {
                    jdbcTemplate.execute(cleaned);
                }
            }
            log.info("PostgreSQL + pgvector polyglot schema initialized successfully");
        } catch (Exception e) {
            log.warn("Could not initialize PostgreSQL pgvector schema: {}", e.getMessage());
        }
    }
}
