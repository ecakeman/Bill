package dev.billing.api;

import dev.billing.api.Responses.PlanResponse;
import dev.billing.api.Responses.Response;
import dev.billing.application.CatalogQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/plans")
public class PlanQueryController {
  private final CatalogQueryService catalog;

  public PlanQueryController(CatalogQueryService catalog) {
    this.catalog = catalog;
  }

  @GetMapping("/{id}")
  public Response<PlanResponse> plan(@PathVariable String id) {
    return new Response<>(PlanResponse.from(catalog.plan(id)));
  }
}
