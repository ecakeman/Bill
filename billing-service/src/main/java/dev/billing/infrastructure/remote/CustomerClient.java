package dev.billing.infrastructure.remote;

import dev.billing.infrastructure.remote.RemoteModels.*;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(name = "customer-service", url = "${clients.customer.url:}")
public interface CustomerClient {
  @GetMapping("/internal/customers/{id}")
  Envelope<Customer> get(@PathVariable("id") String id);
}
