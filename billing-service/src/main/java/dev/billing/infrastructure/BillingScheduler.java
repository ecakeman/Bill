package dev.billing.infrastructure;

import dev.billing.application.BillingRunner;
import java.time.Clock;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = "billing.scheduler.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingScheduler {
  private static final Logger log = LoggerFactory.getLogger(BillingScheduler.class);
  private final BillingRunner runner;
  private final Clock clock;

  public BillingScheduler(BillingRunner runner, Clock clock) {
    this.runner = runner;
    this.clock = clock;
  }

  @Scheduled(
      fixedDelayString = "${billing.scheduler.delay-ms:60000}",
      initialDelayString = "${billing.scheduler.delay-ms:60000}")
  public void run() {
    var result = runner.run(LocalDate.now(clock), 100);
    if (result.processedSubscriptions() > 0)
      log.info(
          "Billing batch processed={} invoices={} failures={}",
          result.processedSubscriptions(),
          result.invoiceIds().size(),
          result.failures().size());
  }
}
