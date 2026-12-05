package dev.billing.infrastructure.remote;

import dev.billing.application.BillingException;
import dev.billing.infrastructure.remote.RemoteModels.*;
import feign.FeignException;
import io.github.resilience4j.circuitbreaker.*;
import io.github.resilience4j.retry.*;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Only read-only reference lookups are retried; no default data or cached price fallback. */
@Component
public class ReferenceGateway {
  private final CustomerClient customers;
  private final CatalogClient catalog;
  private final CircuitBreakerRegistry breakers;
  private final Retry retry;

  public ReferenceGateway(
      CustomerClient customers,
      CatalogClient catalog,
      @Value("${billing.remote.breaker-open-seconds:10}") long openSeconds) {
    this.customers = customers;
    this.catalog = catalog;
    breakers =
        CircuitBreakerRegistry.of(
            CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(openSeconds))
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordException(ReferenceGateway::transientFailure)
                .build());
    retry =
        Retry.of(
            "reference-reads",
            RetryConfig.custom()
                .maxAttempts(2)
                .waitDuration(Duration.ofMillis(100))
                .retryOnException(ReferenceGateway::transientFailure)
                .build());
  }

  public Customer customer(String id) {
    Customer c = read("customer", () -> customers.get(id).data());
    if (c == null || !id.equals(c.id()) || !c.active() || c.name() == null || c.email() == null)
      throw BillingException.invalid("Customer is inactive or invalid");
    return c;
  }

  public Plan plan(String id) {
    Plan p = read("catalog", () -> catalog.current(id).data());
    if (p == null
        || !id.equals(p.id())
        || !p.active()
        || !"CNY".equals(p.currency())
        || !"MONTHLY".equals(p.billingPeriod())
        || p.price() == null
        || p.setupFee() == null
        || p.price().signum() < 0
        || p.setupFee().signum() < 0
        || p.price().scale() > 2
        || p.setupFee().scale() > 2
        || p.price().precision() > 12
        || p.setupFee().precision() > 12
        || p.version() == null
        || p.version().isBlank()
        || p.name() == null)
      throw BillingException.invalid("Catalog returned an inactive or unsupported price");
    return p;
  }

  private <T> T read(String name, Supplier<T> read) {
    try {
      return Retry.decorateSupplier(
              retry, CircuitBreaker.decorateSupplier(breakers.circuitBreaker(name), read))
          .get();
    } catch (FeignException ex) {
      if (ex.status() == 404) throw BillingException.invalid(name + " reference does not exist");
      throw new BillingException(
          503, "DEPENDENCY_UNAVAILABLE", name + " lookup unavailable; retry later");
    } catch (CallNotPermittedException ex) {
      throw new BillingException(
          503, "DEPENDENCY_UNAVAILABLE", name + " circuit is open; retry later");
    }
  }

  private static boolean transientFailure(Throwable ex) {
    return ex instanceof FeignException f && (f.status() < 0 || f.status() >= 500);
  }
}
