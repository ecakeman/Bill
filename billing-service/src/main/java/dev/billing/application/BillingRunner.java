package dev.billing.application;

import dev.billing.application.Models.*;
import dev.billing.infrastructure.persistence.SubscriptionMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class BillingRunner {
  private static final Logger log = LoggerFactory.getLogger(BillingRunner.class);
  private final BillingService billing;
  private final SubscriptionMapper subscriptions;

  public BillingRunner(BillingService billing, SubscriptionMapper subscriptions) {
    this.billing = billing;
    this.subscriptions = subscriptions;
  }

  public RunResult run(LocalDate through, int limit) {
    billing.validateThrough(through);
    if (limit < 1 || limit > 200) throw BillingException.invalid("limit must be between 1 and 200");
    var ids = subscriptions.due(through, limit);
    var invoices = new ArrayList<String>();
    var failures = new ArrayList<RunFailure>();
    for (String id : ids) {
      try {
        invoices.addAll(billing.billSubscription(id, through));
      } catch (RuntimeException ex) {
        String code = ex instanceof BillingException b ? b.code() : "BILLING_FAILED";
        failures.add(new RunFailure(id, code));
        log.error("Billing failed subscriptionId={} code={}", id, code, ex);
      }
    }
    return new RunResult(ids.size(), invoices, failures);
  }
}
