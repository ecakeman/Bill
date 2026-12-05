package dev.billing.customer.api;

import dev.billing.customer.application.CustomerService;
import dev.billing.customer.domain.Customer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/customers")
public class CustomerController {
  private final CustomerService service;

  public CustomerController(CustomerService service) {
    this.service = service;
  }

  @GetMapping("/{id}")
  public ApiResponse<Customer> get(@PathVariable String id) {
    return new ApiResponse<>(service.get(id));
  }

  public record ApiResponse<T>(T data) {}
}
