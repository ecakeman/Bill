package dev.billing.catalog.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.billing.catalog.domain.Plan;
import dev.billing.catalog.infrastructure.PlanMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class CatalogServiceTest {
  private final PlanMapper mapper = mock(PlanMapper.class);
  private final CatalogService service = new CatalogService(mapper);
  private final Plan current =
      new Plan(
          "basic",
          "Basic",
          "v2",
          "CNY",
          new BigDecimal("109.00"),
          new BigDecimal("10.00"),
          "MONTHLY",
          true);

  @Test
  void browsingReadsOwnedDatabase() {
    when(mapper.findCurrent("basic")).thenReturn(current);
    assertEquals(current, service.browse("basic"));
    verify(mapper).findCurrent("basic");
  }

  @Test
  void authoritativePriceReadsOwnedDatabase() {
    when(mapper.findCurrent("basic")).thenReturn(current);
    assertEquals(current, service.current("basic"));
    verify(mapper).findCurrent("basic");
  }

  @Test
  void missingPlanNeverCreatesAZeroPriceFallback() {
    assertThrows(CatalogService.PlanNotFoundException.class, () -> service.current("missing"));
  }
}
