package dev.billing.catalog.application;

import dev.billing.catalog.domain.Plan;
import dev.billing.catalog.infrastructure.PlanMapper;
import org.springframework.stereotype.Service;

@Service
public class CatalogService {
  private final PlanMapper mapper;

  public CatalogService(PlanMapper mapper) {
    this.mapper = mapper;
  }

  public Plan browse(String id) {
    return current(id);
  }

  /** Subscription creation and plan changes MUST use this uncached price authority. */
  public Plan current(String id) {
    Plan plan = mapper.findCurrent(id);
    if (plan == null) {
      throw new PlanNotFoundException();
    }
    return plan;
  }

  public static class PlanNotFoundException extends RuntimeException {
    public PlanNotFoundException() {
      super("Plan does not exist");
    }
  }
}
