package dev.billing.catalog;

import static org.junit.jupiter.api.Assertions.*;

import dev.billing.catalog.application.CatalogService;
import dev.billing.catalog.domain.Plan;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(
    properties = {
      "spring.config.import=", "spring.cloud.nacos.discovery.enabled=false",
      "spring.cloud.nacos.config.enabled=false",
          "spring.cloud.nacos.config.import-check.enabled=false",
      "spring.cloud.discovery.enabled=false"
    })
@Testcontainers
class CatalogInfrastructureIT {
  @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.42");

  @DynamicPropertySource
  static void dependencies(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
    properties.add("spring.datasource.username", MYSQL::getUsername);
    properties.add("spring.datasource.password", MYSQL::getPassword);
  }

  @Autowired CatalogService service;
  @Autowired JdbcTemplate jdbc;

  @Test
  void migrationSeedsPlanAndAuthorityReadsLatestDatabaseVersion() {
    Plan original = service.browse("plan_basic");
    assertEquals(new BigDecimal("99.00"), original.price());
    jdbc.update(
        "UPDATE catalog_plan SET price = ?, version = ? WHERE id = ?",
        "119.00",
        "v2",
        "plan_basic");
    try {
      Plan authority = service.current("plan_basic");
      assertEquals(new BigDecimal("119.00"), authority.price());
      assertEquals("v2", authority.version());
      assertEquals(authority, service.browse("plan_basic"));
    } finally {
      jdbc.update("UPDATE catalog_plan SET price = 99.00, version = 'v1' WHERE id = 'plan_basic'");
    }
  }

  @Test
  void missingPlanHasNoDefaultPrice() {
    assertThrows(CatalogService.PlanNotFoundException.class, () -> service.current("missing"));
  }
}
