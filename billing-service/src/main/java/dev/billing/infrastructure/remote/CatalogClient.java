package dev.billing.infrastructure.remote;

import dev.billing.infrastructure.remote.RemoteModels.*;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(name = "catalog-service", url = "${clients.catalog.url:}")
public interface CatalogClient {
  @GetMapping("/internal/plans/{id}/current")
  Envelope<Plan> current(@PathVariable("id") String id);
}
