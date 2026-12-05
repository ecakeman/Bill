package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.annotation.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** Persistence rows; domain calculations remain independent of these mutable database carriers. */
public final class Rows {
  private Rows() {}

  public static class Identified {
    @TableId(type = IdType.INPUT)
    public String id;
  }

  @TableName("subscriptions")
  public static class Subscription extends Identified {
    public String customerId, customerName, customerEmail, status, currentSnapshotId;
    public LocalDate anchorDate, nextBillingDate, cancelEffectiveDate;
    public Integer nextPeriodIndex;
    public LocalDateTime createdAt, updatedAt;
  }

  @TableName("price_snapshots")
  public static class PriceSnapshot extends Identified {
    public String subscriptionId, planId, planName, planVersion, currency, billingPeriod;
    public BigDecimal price, setupFee;
    public Integer revision;
    public LocalDate effectiveDate;
    public LocalDateTime createdAt;
  }

  @TableName("subscription_events")
  public static class SubscriptionEvent extends Identified {
    public String subscriptionId, eventType, oldSnapshotId, newSnapshotId, detail;
    public LocalDate effectiveDate;
    public LocalDateTime createdAt;
  }

  @TableName("invoices")
  public static class Invoice extends Identified {
    public String subscriptionId,
        customerId,
        customerName,
        customerEmail,
        invoiceType,
        status,
        currency;
    public String billingKey, originalInvoiceId, voidReason;
    public LocalDate periodStart, periodEnd;
    public BigDecimal total;
    public LocalDateTime createdAt, confirmedAt, voidedAt;
  }

  @TableName("invoice_items")
  public static class InvoiceItem extends Identified {
    public String invoiceId, subscriptionId, snapshotId, feeType, description;
    public LocalDate periodStart, periodEnd;
    public BigDecimal unitPrice, quantity, amount;
  }

  @TableName("invoice_adjustments")
  public static class InvoiceAdjustment extends Identified {
    public String originalInvoiceId, adjustmentInvoiceId, reason, adjustmentType;
    public BigDecimal amount;
    public LocalDateTime createdAt;
  }

  @TableName("billing_executions")
  public static class BillingExecution extends Identified {
    public String subscriptionId, invoiceId;
    public LocalDate periodStart, periodEnd;
    public LocalDateTime completedAt;
  }

  @TableName("idempotency_records")
  public static class Idempotency {
    @TableId(type = IdType.INPUT)
    public String idempotencyKey;

    public String requestHash, resourceId;
    public LocalDateTime createdAt;
  }
}
