package dev.billing.customer.application;

import dev.billing.customer.domain.Customer;
import dev.billing.customer.infrastructure.CustomerMapper;
import org.springframework.stereotype.Service;

@Service
public class CustomerService {
  private final CustomerMapper mapper;

  public CustomerService(CustomerMapper mapper) {
    this.mapper = mapper;
  }

  public Customer get(String id) {
    Customer customer = mapper.findById(id);
    if (customer == null) {
      throw new CustomerNotFoundException();
    }
    return customer;
  }

  public static class CustomerNotFoundException extends RuntimeException {
    public CustomerNotFoundException() {
      super("Customer does not exist");
    }
  }
}
