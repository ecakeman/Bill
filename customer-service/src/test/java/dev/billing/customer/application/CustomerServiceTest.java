package dev.billing.customer.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.billing.customer.domain.Customer;
import dev.billing.customer.infrastructure.CustomerMapper;
import org.junit.jupiter.api.Test;

class CustomerServiceTest {
  private final CustomerMapper mapper = mock(CustomerMapper.class);
  private final CustomerService service = new CustomerService(mapper);

  @Test
  void returnsCustomerFromOwnedDatabase() {
    Customer expected = new Customer("cus_demo", "Demo", "demo@example.test", true);
    when(mapper.findById("cus_demo")).thenReturn(expected);
    assertEquals(expected, service.get("cus_demo"));
  }

  @Test
  void missingCustomerDoesNotBecomeADefaultCustomer() {
    assertThrows(CustomerService.CustomerNotFoundException.class, () -> service.get("missing"));
  }
}
