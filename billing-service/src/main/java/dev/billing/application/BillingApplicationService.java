package dev.billing.application;

import dev.billing.domain.BillingCalendar;
import dev.billing.domain.BillingCalendar.Period;
import dev.billing.infrastructure.persistence.ExecutionMapper;
import dev.billing.infrastructure.persistence.InvoiceMapper;
import dev.billing.infrastructure.persistence.Rows.BillingExecution;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.SnapshotMapper;
import dev.billing.infrastructure.persistence.SubscriptionMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BillingApplicationService {
  private static final int MAX_PERIODS_PER_RUN = 120;
  private final SubscriptionMapper subscriptions;
  private final SubscriptionRecords records;
  private final SnapshotMapper snapshots;
  private final InvoiceMapper invoices;
  private final InvoiceApplicationService invoiceService;
  private final ExecutionMapper executions;
  private final BillingTime time;

  BillingApplicationService(
      SubscriptionMapper subscriptions,
      SubscriptionRecords records,
      SnapshotMapper snapshots,
      InvoiceMapper invoices,
      InvoiceApplicationService invoiceService,
      ExecutionMapper executions,
      BillingTime time) {
    this.subscriptions = subscriptions;
    this.records = records;
    this.snapshots = snapshots;
    this.invoices = invoices;
    this.invoiceService = invoiceService;
    this.executions = executions;
    this.time = time;
  }

  public List<String> dueSubscriptions(LocalDate through, int limit) {
    validateThroughDate(through);
    if (limit < 1 || limit > 200) throw BillingException.invalid("limit must be between 1 and 200");
    return subscriptions.due(through, limit);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<String> billSubscription(String id, LocalDate throughDate) {
    validateThroughDate(throughDate);
    return generateForLockedSubscription(records.lock(id), throughDate);
  }

  /**
   * A plan change or cancellation must bill the current period before changing the subscription.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  void catchUpForLockedSubscription(Subscription subscription, LocalDate through) {
    generateForLockedSubscription(subscription, through);
    if (!subscription.nextBillingDate.isAfter(through)) {
      throw BillingException.conflict(
          "More than 120 periods are due; run billing batches before changing the subscription");
    }
  }

  /** Caller holds this subscription's SELECT FOR UPDATE lock throughout its write transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  List<String> generateForLockedSubscription(Subscription subscription, LocalDate through) {
    List<String> generated = new ArrayList<>();
    if (!"ACTIVE".equals(subscription.status)) return generated;
    for (int cycle = 0;
        cycle < MAX_PERIODS_PER_RUN && !subscription.nextBillingDate.isAfter(through);
        cycle++) {
      Period period =
          BillingCalendar.monthlyPeriod(subscription.anchorDate, subscription.nextPeriodIndex);
      if (subscription.cancelEffectiveDate != null
          && !period.start().isBefore(subscription.cancelEffectiveDate)) break;
      String key = billingKey(subscription.id, period.start());
      if (invoices.byBillingKey(key) == null) {
        generated.add(chargePeriod(subscription, period, key));
      }
      subscription.nextPeriodIndex++;
      subscription.nextBillingDate = period.end();
    }
    if (subscription.cancelEffectiveDate != null
        && !through.isBefore(subscription.cancelEffectiveDate)
        && !subscription.nextBillingDate.isBefore(subscription.cancelEffectiveDate)) {
      subscription.status = "CANCELLED";
      records.recordEvent(
          subscription,
          "CANCELLED",
          subscription.cancelEffectiveDate,
          null,
          null,
          "Scheduled cancellation completed");
    }
    records.save(subscription);
    return generated;
  }

  private String chargePeriod(Subscription subscription, Period period, String billingKey) {
    PriceSnapshot price = snapshots.at(subscription.id, period.start());
    if (price == null)
      throw BillingException.inconsistent("No effective price snapshot for period");
    Invoice invoice = invoiceService.createPeriodic(subscription, period, billingKey, price);
    BillingExecution execution = new BillingExecution();
    execution.id = UUID.randomUUID().toString();
    execution.subscriptionId = subscription.id;
    execution.invoiceId = invoice.id;
    execution.periodStart = period.start();
    execution.periodEnd = period.end();
    execution.completedAt = time.utcNow();
    executions.insert(execution);
    return invoice.id;
  }

  static String billingKey(String subscriptionId, LocalDate start) {
    return subscriptionId + ":" + start;
  }

  private void validateThroughDate(LocalDate date) {
    if (date == null || date.isAfter(time.today())) {
      throw BillingException.invalid("Billing throughDate cannot be in the future");
    }
  }
}
