package dev.billing.application;

import dev.billing.application.Models.ChangePlan;
import dev.billing.application.Models.ChangeResult;
import dev.billing.domain.BillingCalendar;
import dev.billing.domain.BillingCalendar.Period;
import dev.billing.domain.Money;
import dev.billing.domain.Proration;
import dev.billing.infrastructure.persistence.AdjustmentMapper;
import dev.billing.infrastructure.persistence.InvoiceMapper;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.SnapshotMapper;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.stereotype.Service;

@Service
public class PlanChangeApplicationService {
  private final IdempotentReferenceWrite referenceWrites;
  private final ReferenceGateway references;
  private final SubscriptionRecords records;
  private final BillingApplicationService billing;
  private final InvoiceApplicationService invoiceService;
  private final InvoiceMapper invoices;
  private final SnapshotMapper snapshots;
  private final AdjustmentMapper adjustments;
  private final BillingTime time;

  PlanChangeApplicationService(
      IdempotentReferenceWrite referenceWrites,
      ReferenceGateway references,
      SubscriptionRecords records,
      BillingApplicationService billing,
      InvoiceApplicationService invoiceService,
      InvoiceMapper invoices,
      SnapshotMapper snapshots,
      AdjustmentMapper adjustments,
      BillingTime time) {
    this.referenceWrites = referenceWrites;
    this.references = references;
    this.records = records;
    this.billing = billing;
    this.invoiceService = invoiceService;
    this.invoices = invoices;
    this.snapshots = snapshots;
    this.adjustments = adjustments;
    this.time = time;
  }

  public ChangeResult changePlan(String id, String key, ChangePlan command) {
    return referenceWrites.execute(
        key,
        "change-plan:" + id,
        command,
        () -> readTargetPlan(id, command.planId()),
        plan -> applyChange(id, plan),
        adjustmentId -> new ChangeResult(records.detail(id), invoiceService.invoice(adjustmentId)));
  }

  private Plan readTargetPlan(String subscriptionId, String planId) {
    try {
      return references.plan(planId);
    } catch (BillingException lookupFailure) {
      // A missing or ineligible subscription had priority over a catalog failure in the API.
      // On this failure-only path a plain read suffices: no business mutation will follow.
      requireChangeable(records.find(subscriptionId), time.today());
      throw lookupFailure;
    }
  }

  private String applyChange(String id, Plan authoritativePlan) {
    Subscription subscription = records.lock(id);
    LocalDate effective = time.today();
    requireChangeable(subscription, effective);
    PriceSnapshot previous = records.currentSnapshot(subscription);
    if (previous.planId.equals(authoritativePlan.id())
        && previous.planVersion.equals(authoritativePlan.version())) {
      throw BillingException.conflict("Subscription already uses this plan version");
    }
    billing.catchUpForLockedSubscription(subscription, effective);
    Period period = BillingCalendar.periodContaining(subscription.anchorDate, effective);
    Invoice original =
        invoices.lockByBillingKey(BillingApplicationService.billingKey(id, period.start()));
    if (original == null)
      throw BillingException.inconsistent("The billed period has no original invoice");
    if ("VOID".equals(original.status))
      throw BillingException.conflict("A valid current-period invoice is required");
    BigDecimal amount =
        prorationAmount(subscription, previous, authoritativePlan, original, period, effective);
    PriceSnapshot current =
        records.appendSnapshot(subscription, authoritativePlan, effective, previous.revision + 1);
    Invoice adjustment =
        invoiceService.createProrationAdjustment(
            subscription, original, previous, current, period, amount);
    subscription.currentSnapshotId = current.id;
    records.save(subscription);
    records.recordEvent(
        subscription,
        "PLAN_CHANGED",
        effective,
        previous.id,
        current.id,
        "Adjustment invoice " + adjustment.id);
    return adjustment.id;
  }

  private BigDecimal prorationAmount(
      Subscription subscription,
      PriceSnapshot previous,
      Plan plan,
      Invoice original,
      Period period,
      LocalDate effective) {
    PriceSnapshot baseline = snapshots.dayBaseline(subscription.id, effective);
    BigDecimal baselinePrice = baseline == null ? previous.price : baseline.price;
    // Round the same-day net target once, then deduct posted non-void proration adjustments.
    BigDecimal target = Proration.calculate(baselinePrice, plan.price(), period, effective);
    return Money.amount(target.subtract(adjustments.dailyProrationTotal(original.id, effective)));
  }

  private static void requireChangeable(Subscription subscription, LocalDate date) {
    if (!"ACTIVE".equals(subscription.status)
        || subscription.cancelEffectiveDate != null
        || date.isBefore(subscription.anchorDate)) {
      throw BillingException.conflict(
          "Plan changes require a started active subscription without scheduled cancellation");
    }
  }
}
