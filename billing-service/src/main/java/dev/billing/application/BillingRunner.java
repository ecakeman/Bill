package dev.billing.application;

import dev.billing.application.Models.RunFailure;
import dev.billing.application.Models.RunResult;
import java.time.LocalDate;
import java.util.ArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class BillingRunner {
  private static final Logger log = LoggerFactory.getLogger(BillingRunner.class);
  private final BillingApplicationService billing;

  public BillingRunner(BillingApplicationService billing) {
    this.billing = billing;
  }

  public RunResult run(LocalDate through, int limit) {
    var ids = billing.dueSubscriptions(through, limit);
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
