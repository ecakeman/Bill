package dev.billing.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import dev.billing.application.Models.AdjustInvoice;
import dev.billing.application.Models.InvoiceSummary;
import dev.billing.application.Models.InvoiceView;
import dev.billing.domain.BillingCalendar.Period;
import dev.billing.domain.Money;
import dev.billing.infrastructure.persistence.AdjustmentMapper;
import dev.billing.infrastructure.persistence.InvoiceMapper;
import dev.billing.infrastructure.persistence.ItemMapper;
import dev.billing.infrastructure.persistence.Rows.Idempotency;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import dev.billing.infrastructure.persistence.Rows.InvoiceAdjustment;
import dev.billing.infrastructure.persistence.Rows.InvoiceItem;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.SubscriptionMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InvoiceApplicationService {
  private static final BigDecimal MAX_MANUAL_ADJUSTMENT = new BigDecimal("9999999999.99");
  private final InvoiceMapper invoices;
  private final ItemMapper items;
  private final AdjustmentMapper adjustments;
  private final SubscriptionMapper subscriptions;
  private final SubscriptionRecords records;
  private final IdempotencyService idempotency;
  private final BillingTime time;

  InvoiceApplicationService(
      InvoiceMapper invoices,
      ItemMapper items,
      AdjustmentMapper adjustments,
      SubscriptionMapper subscriptions,
      SubscriptionRecords records,
      IdempotencyService idempotency,
      BillingTime time) {
    this.invoices = invoices;
    this.items = items;
    this.adjustments = adjustments;
    this.subscriptions = subscriptions;
    this.records = records;
    this.idempotency = idempotency;
    this.time = time;
  }

  @Transactional(readOnly = true)
  public List<InvoiceSummary> invoices(String subscriptionId) {
    return invoices(subscriptionId, 200, 0);
  }

  @Transactional(readOnly = true)
  public List<InvoiceSummary> invoices(String subscriptionId, int limit, int offset) {
    if (limit < 1 || limit > 200 || offset < 0) {
      throw BillingException.invalid("limit must be 1..200 and offset must be nonnegative");
    }
    if (subscriptions.selectById(subscriptionId) == null)
      throw BillingException.missing("Subscription");
    return invoices
        .selectList(
            new QueryWrapper<Invoice>()
                .eq("subscription_id", subscriptionId)
                .orderByAsc("period_start", "created_at", "id")
                .last("LIMIT " + limit + " OFFSET " + offset))
        .stream()
        .map(BillingViews::invoiceSummary)
        .toList();
  }

  @Transactional(readOnly = true)
  public InvoiceView invoice(String id) {
    Invoice invoice = invoices.selectById(id);
    if (invoice == null) throw BillingException.missing("Invoice");
    return BillingViews.invoiceView(
        invoice,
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
    LockedInvoiceContext locked = lockInvoice(id);
    Invoice invoice = locked.invoice();
    if ("CONFIRMED".equals(invoice.status)) return invoice(id);
    if (!"DRAFT".equals(invoice.status))
      throw BillingException.conflict("Only draft invoices may be confirmed");
    if (invoice.originalInvoiceId != null) {
      Invoice original = invoices.selectById(invoice.originalInvoiceId);
      if (original == null || !original.subscriptionId.equals(invoice.subscriptionId)) {
        throw BillingException.inconsistent(
            "Adjustment does not reference an original invoice of this subscription");
      }
      if (!"CONFIRMED".equals(original.status)) {
        throw BillingException.conflict("Confirm the original invoice before its adjustment");
      }
    }
    BigDecimal sum =
        items.selectList(new QueryWrapper<InvoiceItem>().eq("invoice_id", id)).stream()
            .map(item -> item.amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    if (sum.compareTo(invoice.total) != 0)
      throw BillingException.inconsistent("Invoice total does not match items");
    invoice.status = "CONFIRMED";
    invoice.confirmedAt = time.utcNow();
    invoices.updateById(invoice);
    records.recordEvent(
        locked.subscription(), "INVOICE_CONFIRMED", time.today(), null, null, "Invoice " + id);
    return invoice(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public InvoiceView voidInvoice(String id, String reason) {
    requireReason(reason);
    LockedInvoiceContext locked = lockInvoice(id);
    Invoice invoice = locked.invoice();
    if ("VOID".equals(invoice.status)) return invoice(id);
    if (!"DRAFT".equals(invoice.status)) {
      throw BillingException.conflict("Confirmed invoices are immutable; create an adjustment");
    }
    if (invoices.activeAdjustments(id) > 0) {
      throw BillingException.conflict(
          "Void dependent draft adjustments before the original invoice");
    }
    invoice.status = "VOID";
    invoice.voidReason = reason;
    invoice.voidedAt = time.utcNow();
    invoices.updateById(invoice);
    records.recordEvent(
        locked.subscription(),
        "INVOICE_VOIDED",
        time.today(),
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
    BigDecimal amount = command.amount();
    if (amount == null
        || amount.signum() == 0
        || amount.scale() > 2
        || amount.abs().compareTo(MAX_MANUAL_ADJUSTMENT) > 0) {
      throw BillingException.invalid(
          "Adjustment must be a nonzero amount with at most two decimal places and ten integer"
              + " digits");
    }
    LockedInvoiceContext locked = lockInvoice(id);
    Invoice original = locked.invoice();
    if (!"CONFIRMED".equals(original.status) || !"PERIODIC".equals(original.invoiceType)) {
      throw BillingException.conflict("Manual adjustments require a confirmed periodic invoice");
    }
    InvoiceLine creditOrCharge =
        new InvoiceLine(
            null, "MANUAL", command.reason(), amount, BigDecimal.ONE, Money.amount(amount));
    Invoice adjustment =
        createAdjustment(locked.subscription(), original, original.periodStart, creditOrCharge);
    records.recordEvent(
        locked.subscription(),
        "INVOICE_ADJUSTED",
        time.today(),
        null,
        null,
        "Adjustment " + adjustment.id + " for " + id);
    idempotency.complete(claim, adjustment.id);
    return invoice(adjustment.id);
  }

  private LockedInvoiceContext lockInvoice(String id) {
    // Discover ownership without a lock. All writers acquire the subscription before the invoice.
    String subscriptionId = invoices.subscriptionIdOf(id);
    if (subscriptionId == null) throw BillingException.missing("Invoice");
    Subscription subscription = records.lock(subscriptionId);
    Invoice locked = invoices.lock(id);
    if (locked == null || !subscription.id.equals(locked.subscriptionId)) {
      throw BillingException.inconsistent("Invoice ownership changed during locking");
    }
    return new LockedInvoiceContext(subscription, locked);
  }

  private record LockedInvoiceContext(Subscription subscription, Invoice invoice) {}

  /**
   * Caller holds the parent subscription lock. The invoice and its lines share the caller's
   * transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Invoice createPeriodic(
      Subscription subscription, Period period, String billingKey, PriceSnapshot price) {
    BigDecimal setup = period.index() == 0 ? Money.price(price.setupFee) : BigDecimal.ZERO;
    Invoice invoice =
        newDraft(subscription, "PERIODIC", period.start(), period.end(), price.price.add(setup));
    invoice.billingKey = billingKey;
    invoices.insert(invoice);
    insertItem(
        invoice,
        new InvoiceLine(
            price.id, "RECURRING", price.planName, price.price, BigDecimal.ONE, price.price));
    if (setup.signum() != 0) {
      insertItem(
          invoice,
          new InvoiceLine(
              price.id, "ONE_TIME", "Subscription setup fee", setup, BigDecimal.ONE, setup));
    }
    return invoice;
  }

  /** The caller has locked the subscription and the original periodic invoice. */
  @Transactional(propagation = Propagation.MANDATORY)
  Invoice createProrationAdjustment(
      Subscription subscription,
      Invoice original,
      PriceSnapshot previous,
      PriceSnapshot current,
      Period period,
      BigDecimal amount) {
    long remainingDays = ChronoUnit.DAYS.between(current.effectiveDate, period.end());
    BigDecimal quantity =
        BigDecimal.valueOf(remainingDays)
            .divide(BigDecimal.valueOf(period.days()), 18, Money.ROUNDING);
    String reason =
        "Plan change "
            + previous.planId
            + " -> "
            + current.planId
            + "; "
            + remainingDays
            + "/"
            + period.days()
            + " days";
    InvoiceLine line =
        new InvoiceLine(
            current.id,
            "PRORATION",
            reason,
            current.price.subtract(previous.price),
            quantity,
            amount);
    return createAdjustment(subscription, original, current.effectiveDate, line);
  }

  private Invoice createAdjustment(
      Subscription subscription, Invoice original, LocalDate start, InvoiceLine line) {
    Invoice adjustment =
        newDraft(subscription, "ADJUSTMENT", start, original.periodEnd, line.amount());
    adjustment.originalInvoiceId = original.id;
    invoices.insert(adjustment);
    insertItem(adjustment, line);
    InvoiceAdjustment relation = new InvoiceAdjustment();
    relation.id = UUID.randomUUID().toString();
    relation.originalInvoiceId = original.id;
    relation.adjustmentInvoiceId = adjustment.id;
    relation.adjustmentType = line.type();
    relation.reason = line.description();
    relation.amount = line.amount();
    relation.createdAt = time.utcNow();
    adjustments.insert(relation);
    return adjustment;
  }

  private Invoice newDraft(
      Subscription subscription, String type, LocalDate start, LocalDate end, BigDecimal total) {
    Invoice invoice = new Invoice();
    invoice.id = UUID.randomUUID().toString();
    invoice.subscriptionId = subscription.id;
    invoice.customerId = subscription.customerId;
    invoice.customerName = subscription.customerName;
    invoice.customerEmail = subscription.customerEmail;
    invoice.invoiceType = type;
    invoice.status = "DRAFT";
    invoice.currency = Money.CURRENCY;
    invoice.periodStart = start;
    invoice.periodEnd = end;
    invoice.total = Money.amount(total);
    invoice.createdAt = time.utcNow();
    return invoice;
  }

  private void insertItem(Invoice invoice, InvoiceLine line) {
    InvoiceItem item = new InvoiceItem();
    item.id = UUID.randomUUID().toString();
    item.invoiceId = invoice.id;
    item.subscriptionId = invoice.subscriptionId;
    item.snapshotId = line.snapshotId();
    item.feeType = line.type();
    item.description = line.description();
    item.unitPrice = Money.amount(line.unitPrice());
    item.quantity = line.quantity();
    item.amount = Money.amount(line.amount());
    item.periodStart = invoice.periodStart;
    item.periodEnd = invoice.periodEnd;
    items.insert(item);
  }

  private record InvoiceLine(
      String snapshotId,
      String type,
      String description,
      BigDecimal unitPrice,
      BigDecimal quantity,
      BigDecimal amount) {}

  private static void requireReason(String reason) {
    if (reason == null || reason.isBlank() || reason.length() > 500) {
      throw BillingException.invalid("Reason must contain 1..500 characters");
    }
  }
}
