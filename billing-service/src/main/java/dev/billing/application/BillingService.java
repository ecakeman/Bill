package dev.billing.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import dev.billing.application.Models.*;
import dev.billing.domain.*;
import dev.billing.infrastructure.persistence.*;
import dev.billing.infrastructure.persistence.Rows.*;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Application transactions. All mutations of an existing subscription take its row lock first. */
@Service
public class BillingService {
  private final SubscriptionMapper subscriptions;
  private final SnapshotMapper snapshots;
  private final EventMapper events;
  private final InvoiceMapper invoiceMapper;
  private final ItemMapper items;
  private final AdjustmentMapper adjustments;
  private final ExecutionMapper executions;
  private final IdempotencyService idempotency;
  private final ReferenceGateway references;
  private final Clock clock;

  public BillingService(
      SubscriptionMapper subscriptions,
      SnapshotMapper snapshots,
      EventMapper events,
      InvoiceMapper invoiceMapper,
      ItemMapper items,
      AdjustmentMapper adjustments,
      ExecutionMapper executions,
      IdempotencyService idempotency,
      ReferenceGateway references,
      Clock clock) {
    this.subscriptions = subscriptions;
    this.snapshots = snapshots;
    this.events = events;
    this.invoiceMapper = invoiceMapper;
    this.items = items;
    this.adjustments = adjustments;
    this.executions = executions;
    this.idempotency = idempotency;
    this.references = references;
    this.clock = clock;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SubscriptionView create(String key, CreateSubscription command) {
    Idempotency claim = idempotency.claim(key, "create-subscription", command);
    if (claim.resourceId != null) return subscription(claim.resourceId);
    if (command.startDate() == null
        || command.startDate().isBefore(LocalDate.of(2000, 1, 1))
        || command.startDate().isAfter(today().plusYears(5)))
      throw BillingException.invalid(
          "startDate must be between 2000-01-01 and five years from today");
    var customer = references.customer(command.customerId());
    var plan = references.plan(command.planId());
    Subscription s = new Subscription();
    s.id = id();
    s.customerId = customer.id();
    s.customerName = customer.name();
    s.customerEmail = customer.email();
    s.status = "PENDING";
    s.anchorDate = command.startDate();
    s.nextBillingDate = s.anchorDate;
    s.nextPeriodIndex = 0;
    s.createdAt = now();
    s.updatedAt = s.createdAt;
    subscriptions.insert(s);
    PriceSnapshot price = snapshot(s, plan, s.anchorDate, 1);
    s.currentSnapshotId = price.id;
    subscriptions.updateById(s);
    event(
        s,
        "CREATED",
        s.anchorDate,
        null,
        price.id,
        "Subscription created with authoritative catalog price");
    idempotency.complete(claim, s.id);
    return subscription(s.id);
  }

  @Transactional(readOnly = true)
  public SubscriptionView subscription(String id) {
    Subscription s = subscriptions.selectById(id);
    if (s == null) throw BillingException.missing("Subscription");
    return new SubscriptionView(
        s,
        snapshots.selectById(s.currentSnapshotId),
        events.selectList(
            new QueryWrapper<SubscriptionEvent>()
                .eq("subscription_id", id)
                .orderByAsc("created_at", "id")));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SubscriptionView activate(String id) {
    Subscription s = locked(id);
    if ("ACTIVE".equals(s.status)) return subscription(id);
    if (!"PENDING".equals(s.status))
      throw BillingException.conflict("Only pending subscriptions may be activated");
    s.status = "ACTIVE";
    save(s);
    event(s, "ACTIVATED", s.anchorDate, null, s.currentSnapshotId, "Subscription activated");
    return subscription(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SubscriptionView cancel(String id) {
    Subscription s = locked(id);
    LocalDate businessDate = today();
    if ("CANCELLED".equals(s.status) || s.cancelEffectiveDate != null) return subscription(id);
    if ("PENDING".equals(s.status) || businessDate.isBefore(s.anchorDate)) {
      s.status = "CANCELLED";
      s.cancelEffectiveDate = businessDate;
      save(s);
      event(s, "CANCELLED", businessDate, null, null, "Cancelled before charging");
      return subscription(id);
    }
    generateLocked(s, businessDate);
    ensureCaughtUp(s, businessDate);
    s.cancelEffectiveDate = BillingCalendar.periodContaining(s.anchorDate, businessDate).end();
    save(s);
    event(
        s,
        "CANCELLATION_SCHEDULED",
        s.cancelEffectiveDate,
        null,
        null,
        "Cancellation at current period end; no refund");
    return subscription(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChangeResult changePlan(String id, String key, ChangePlan command) {
    Idempotency claim = idempotency.claim(key, "change-plan:" + id, command);
    if (claim.resourceId != null)
      return new ChangeResult(subscription(id), invoice(claim.resourceId));
    Subscription s = locked(id);
    LocalDate businessDate = today();
    if (!"ACTIVE".equals(s.status)
        || s.cancelEffectiveDate != null
        || businessDate.isBefore(s.anchorDate))
      throw BillingException.conflict(
          "Plan changes require a started active subscription without scheduled cancellation");
    Plan plan = references.plan(command.planId());
    PriceSnapshot old = snapshots.selectById(s.currentSnapshotId);
    if (old.planId.equals(plan.id()) && old.planVersion.equals(plan.version()))
      throw BillingException.conflict("Subscription already uses this plan version");
    generateLocked(s, businessDate);
    ensureCaughtUp(s, businessDate);
    var period = BillingCalendar.periodContaining(s.anchorDate, businessDate);
    Invoice original = invoiceMapper.byBillingKey(billingKey(s.id, period.start()));
    if (original == null || "VOID".equals(original.status))
      throw BillingException.conflict("A valid current-period invoice is required");
    PriceSnapshot baseline = snapshots.dayBaseline(s.id, businessDate);
    BigDecimal baselinePrice = baseline == null ? old.price : baseline.price;
    // Round the daily net target once, then subtract existing non-void adjustments.
    // Repeated same-day upgrades/downgrades cannot manufacture pennies by rounding each leg.
    BigDecimal target = Proration.calculate(baselinePrice, plan.price(), period, businessDate);
    BigDecimal delta =
        Money.amount(target.subtract(adjustments.dailyProrationTotal(original.id, businessDate)));
    PriceSnapshot price = snapshot(s, plan, businessDate, old.revision + 1);
    long remaining = ChronoUnit.DAYS.between(businessDate, period.end());
    BigDecimal quantity =
        BigDecimal.valueOf(remaining)
            .divide(BigDecimal.valueOf(period.days()), 18, RoundingMode.HALF_UP);
    Invoice adjustment =
        createAdjustment(
            s,
            original,
            "PRORATION",
            delta,
            "Plan change "
                + old.planId
                + " -> "
                + plan.id()
                + "; "
                + remaining
                + "/"
                + period.days()
                + " days",
            price.id,
            plan.price().subtract(old.price),
            quantity,
            businessDate);
    s.currentSnapshotId = price.id;
    save(s);
    event(s, "PLAN_CHANGED", businessDate, old.id, price.id, "Adjustment invoice " + adjustment.id);
    idempotency.complete(claim, adjustment.id);
    return new ChangeResult(subscription(id), invoice(adjustment.id));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<String> billSubscription(String id, LocalDate throughDate) {
    validateThrough(throughDate);
    return generateLocked(locked(id), throughDate);
  }

  private List<String> generateLocked(Subscription s, LocalDate through) {
    List<String> generated = new ArrayList<>();
    if (!"ACTIVE".equals(s.status)) return generated;
    int cycles = 0;
    while (!s.nextBillingDate.isAfter(through) && cycles++ < 120) {
      var period = BillingCalendar.monthlyPeriod(s.anchorDate, s.nextPeriodIndex);
      if (s.cancelEffectiveDate != null && !period.start().isBefore(s.cancelEffectiveDate)) break;
      String key = billingKey(s.id, period.start());
      Invoice existing = invoiceMapper.byBillingKey(key);
      if (existing == null) {
        PriceSnapshot price = snapshots.at(s.id, period.start());
        if (price == null)
          throw BillingException.conflict("No effective price snapshot for period");
        BigDecimal setup =
            s.nextPeriodIndex == 0 ? Money.price(price.setupFee) : Money.amount(BigDecimal.ZERO);
        Invoice inv =
            newInvoice(s, "PERIODIC", period.start(), period.end(), price.price.add(setup));
        inv.billingKey = key;
        invoiceMapper.insert(inv);
        item(
            inv,
            price.id,
            "RECURRING",
            price.planName,
            price.price,
            BigDecimal.ONE,
            price.price,
            period.start());
        if (setup.signum() != 0)
          item(
              inv,
              price.id,
              "ONE_TIME",
              "Subscription setup fee",
              setup,
              BigDecimal.ONE,
              setup,
              period.start());
        BillingExecution execution = new BillingExecution();
        execution.id = id();
        execution.subscriptionId = s.id;
        execution.invoiceId = inv.id;
        execution.periodStart = period.start();
        execution.periodEnd = period.end();
        execution.completedAt = now();
        executions.insert(execution);
        generated.add(inv.id);
      }
      s.nextPeriodIndex++;
      s.nextBillingDate = period.end();
    }
    if (s.cancelEffectiveDate != null
        && !through.isBefore(s.cancelEffectiveDate)
        && !s.nextBillingDate.isBefore(s.cancelEffectiveDate)) {
      s.status = "CANCELLED";
      event(s, "CANCELLED", s.cancelEffectiveDate, null, null, "Scheduled cancellation completed");
    }
    save(s);
    return generated;
  }

  @Transactional(readOnly = true)
  public List<Invoice> invoices(String subscriptionId) {
    return invoices(subscriptionId, 200, 0);
  }

  @Transactional(readOnly = true)
  public List<Invoice> invoices(String subscriptionId, int limit, int offset) {
    if (limit < 1 || limit > 200 || offset < 0)
      throw BillingException.invalid("limit must be 1..200 and offset must be nonnegative");
    if (subscriptions.selectById(subscriptionId) == null)
      throw BillingException.missing("Subscription");
    return invoiceMapper.selectList(
        new QueryWrapper<Invoice>()
            .eq("subscription_id", subscriptionId)
            .orderByAsc("period_start", "created_at", "id")
            .last("LIMIT " + limit + " OFFSET " + offset));
  }

  @Transactional(readOnly = true)
  public InvoiceView invoice(String id) {
    Invoice inv = invoiceMapper.selectById(id);
    if (inv == null) throw BillingException.missing("Invoice");
    return new InvoiceView(
        inv,
        items.selectList(
            new QueryWrapper<InvoiceItem>().eq("invoice_id", id).orderByAsc("fee_type", "id")),
        adjustments.selectList(
            new QueryWrapper<InvoiceAdjustment>()
                .eq("original_invoice_id", id)
                .or()
                .eq("adjustment_invoice_id", id)
                .orderByAsc("created_at", "id")));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public InvoiceView confirmInvoice(String id) {
    Invoice inv = lockInvoice(id);
    if ("CONFIRMED".equals(inv.status)) return invoice(id);
    if (!"DRAFT".equals(inv.status))
      throw BillingException.conflict("Only draft invoices may be confirmed");
    if (inv.originalInvoiceId != null
        && !"CONFIRMED".equals(invoiceMapper.selectById(inv.originalInvoiceId).status))
      throw BillingException.conflict("Confirm the original invoice before its adjustment");
    BigDecimal sum =
        items.selectList(new QueryWrapper<InvoiceItem>().eq("invoice_id", id)).stream()
            .map(i -> i.amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    if (sum.compareTo(inv.total) != 0)
      throw BillingException.conflict("Invoice total does not match items");
    inv.status = "CONFIRMED";
    inv.confirmedAt = now();
    invoiceMapper.updateById(inv);
    event(locked(inv.subscriptionId), "INVOICE_CONFIRMED", today(), null, null, "Invoice " + id);
    return invoice(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public InvoiceView voidInvoice(String id, String reason) {
    requireReason(reason);
    Invoice inv = lockInvoice(id);
    if ("VOID".equals(inv.status)) return invoice(id);
    if (!"DRAFT".equals(inv.status))
      throw BillingException.conflict("Confirmed invoices are immutable; create an adjustment");
    if (invoiceMapper.activeAdjustments(id) > 0)
      throw BillingException.conflict(
          "Void dependent draft adjustments before the original invoice");
    inv.status = "VOID";
    inv.voidReason = reason;
    inv.voidedAt = now();
    invoiceMapper.updateById(inv);
    event(
        locked(inv.subscriptionId),
        "INVOICE_VOIDED",
        today(),
        null,
        null,
        "Invoice " + id + " voided; reason stored on invoice");
    return invoice(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public InvoiceView adjustInvoice(String id, String key, AdjustInvoice command) {
    Idempotency claim = idempotency.claim(key, "adjust-invoice:" + id, command);
    if (claim.resourceId != null) return invoice(claim.resourceId);
    requireReason(command.reason());
    if (command.amount() == null
        || command.amount().signum() == 0
        || command.amount().scale() > 2
        || command.amount().abs().compareTo(new BigDecimal("9999999999.99")) > 0)
      throw BillingException.invalid(
          "Adjustment must be a nonzero amount with at most two decimal places and ten integer"
              + " digits");
    Invoice original = lockInvoice(id);
    if (!"CONFIRMED".equals(original.status) || !"PERIODIC".equals(original.invoiceType))
      throw BillingException.conflict("Manual adjustments require a confirmed periodic invoice");
    Subscription s = locked(original.subscriptionId);
    Invoice adjustment =
        createAdjustment(
            s,
            original,
            "MANUAL",
            Money.amount(command.amount()),
            command.reason(),
            null,
            command.amount(),
            BigDecimal.ONE,
            original.periodStart);
    event(s, "INVOICE_ADJUSTED", today(), null, null, "Adjustment " + adjustment.id + " for " + id);
    idempotency.complete(claim, adjustment.id);
    return invoice(adjustment.id);
  }

  private Invoice createAdjustment(
      Subscription s,
      Invoice original,
      String type,
      BigDecimal amount,
      String reason,
      String snapshotId,
      BigDecimal unitPrice,
      BigDecimal quantity,
      LocalDate start) {
    Invoice inv = newInvoice(s, "ADJUSTMENT", start, original.periodEnd, amount);
    inv.originalInvoiceId = original.id;
    invoiceMapper.insert(inv);
    item(inv, snapshotId, type, reason, unitPrice, quantity, amount, start);
    InvoiceAdjustment a = new InvoiceAdjustment();
    a.id = id();
    a.originalInvoiceId = original.id;
    a.adjustmentInvoiceId = inv.id;
    a.adjustmentType = type;
    a.reason = reason;
    a.amount = amount;
    a.createdAt = now();
    adjustments.insert(a);
    return inv;
  }

  private Invoice newInvoice(
      Subscription s, String type, LocalDate start, LocalDate end, BigDecimal total) {
    Invoice inv = new Invoice();
    inv.id = id();
    inv.subscriptionId = s.id;
    inv.customerId = s.customerId;
    inv.customerName = s.customerName;
    inv.customerEmail = s.customerEmail;
    inv.invoiceType = type;
    inv.status = "DRAFT";
    inv.currency = "CNY";
    inv.periodStart = start;
    inv.periodEnd = end;
    inv.total = Money.amount(total);
    inv.createdAt = now();
    return inv;
  }

  private void item(
      Invoice inv,
      String snapshotId,
      String type,
      String description,
      BigDecimal unit,
      BigDecimal quantity,
      BigDecimal amount,
      LocalDate start) {
    InvoiceItem i = new InvoiceItem();
    i.id = id();
    i.invoiceId = inv.id;
    i.subscriptionId = inv.subscriptionId;
    i.snapshotId = snapshotId;
    i.feeType = type;
    i.description = description;
    i.unitPrice = Money.amount(unit);
    i.quantity = quantity;
    i.amount = Money.amount(amount);
    i.periodStart = start;
    i.periodEnd = inv.periodEnd;
    items.insert(i);
  }

  private PriceSnapshot snapshot(Subscription s, Plan plan, LocalDate effective, int revision) {
    PriceSnapshot p = new PriceSnapshot();
    p.id = id();
    p.subscriptionId = s.id;
    p.planId = plan.id();
    p.planName = plan.name();
    p.planVersion = plan.version();
    p.currency = plan.currency();
    p.billingPeriod = plan.billingPeriod();
    p.price = Money.price(plan.price());
    p.setupFee = Money.price(plan.setupFee());
    p.effectiveDate = effective;
    p.revision = revision;
    p.createdAt = now();
    snapshots.insert(p);
    return p;
  }

  private void event(
      Subscription s,
      String type,
      LocalDate effective,
      String oldSnapshot,
      String newSnapshot,
      String detail) {
    SubscriptionEvent e = new SubscriptionEvent();
    e.id = id();
    e.subscriptionId = s.id;
    e.eventType = type;
    e.effectiveDate = effective;
    e.oldSnapshotId = oldSnapshot;
    e.newSnapshotId = newSnapshot;
    e.detail = detail;
    e.createdAt = now();
    events.insert(e);
  }

  private Subscription locked(String id) {
    Subscription s = subscriptions.lock(id);
    if (s == null) throw BillingException.missing("Subscription");
    return s;
  }

  private Invoice lockInvoice(String id) {
    Invoice first = invoiceMapper.selectById(id);
    if (first == null) throw BillingException.missing("Invoice");
    locked(first.subscriptionId);
    return invoiceMapper.lock(id);
  }

  private void save(Subscription s) {
    s.updatedAt = now();
    subscriptions.updateById(s);
  }

  private void ensureCaughtUp(Subscription s, LocalDate date) {
    if (!s.nextBillingDate.isAfter(date))
      throw BillingException.conflict(
          "More than 120 periods are due; run billing batches before changing the subscription");
  }

  public void validateThrough(LocalDate date) {
    if (date == null || date.isAfter(today()))
      throw BillingException.invalid("Billing throughDate cannot be in the future");
  }

  private void requireReason(String reason) {
    if (reason == null || reason.isBlank() || reason.length() > 500)
      throw BillingException.invalid("Reason must contain 1..500 characters");
  }

  private String billingKey(String id, LocalDate start) {
    return id + ":" + start;
  }

  private String id() {
    return UUID.randomUUID().toString();
  }

  private LocalDate today() {
    return LocalDate.now(clock);
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }
}
