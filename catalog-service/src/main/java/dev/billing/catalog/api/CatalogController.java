package dev.billing.catalog.api;

import dev.billing.catalog.application.CatalogService;
import dev.billing.catalog.domain.Plan;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/plans")
public class CatalogController {
  private final CatalogService service;

  public CatalogController(CatalogService service) {
    this.service = service;
  }

  @GetMapping("/{id}")
  public ApiResponse<Plan> browse(@PathVariable String id) {
    return new ApiResponse<>(service.browse(id));
  }

  @GetMapping("/{id}/current")
  public ApiResponse<Plan> current(@PathVariable String id) {
    return new ApiResponse<>(service.current(id));
  }

  public record ApiResponse<T>(T data) {}
}
