package dev.billing.api;

import dev.billing.application.CatalogQueryService;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/plans")
public class PlanQueryController {
  public record Response<T>(T data) {}

  private final CatalogQueryService catalog;

  public PlanQueryController(CatalogQueryService catalog) {
    this.catalog = catalog;
  }

  @GetMapping("/{id}")
  public Response<Plan> plan(@PathVariable String id) {
    return new Response<>(catalog.plan(id));
  }
}
