package dev.billing.application;

import dev.billing.application.Models.PlanView;
import dev.billing.infrastructure.cache.CatalogReadCache;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import org.springframework.stereotype.Service;

/** Read-only catalog browsing. Subscription writes call ReferenceGateway directly. */
@Service
public class CatalogQueryService {
  private final CatalogReadCache cache;
  private final ReferenceGateway references;

  public CatalogQueryService(CatalogReadCache cache, ReferenceGateway references) {
    this.cache = cache;
    this.references = references;
  }

  public PlanView plan(String id) {
    if (id == null || id.isBlank() || id.length() > 64) {
      throw BillingException.invalid("Plan ID must contain 1..64 characters");
    }
    Plan plan =
        cache
            .get(id)
            .orElseGet(
                () -> {
                  Plan current = references.plan(id);
                  cache.put(current);
                  return current;
                });
    return new PlanView(
        plan.id(),
        plan.name(),
        plan.version(),
        plan.currency(),
        plan.price(),
        plan.setupFee(),
        plan.billingPeriod(),
        plan.active());
  }
}
