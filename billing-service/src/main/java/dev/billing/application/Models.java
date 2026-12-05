package dev.billing.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public final class Models {
  private Models() {}

  public record CreateSubscription(String customerId, String planId, LocalDate startDate) {}

  public record ChangePlan(String planId) {}

  public record AdjustInvoice(BigDecimal amount, String reason) {}

  public record SubscriptionDetails(
      String id,
      String customerId,
      String customerName,
      String customerEmail,
      String status,
      String currentSnapshotId,
      LocalDate anchorDate,
      LocalDate nextBillingDate,
      LocalDate cancelEffectiveDate,
      Integer nextPeriodIndex,
      LocalDateTime createdAt,
      LocalDateTime updatedAt) {}

  public record PriceSnapshotView(
      String id,
      String subscriptionId,
      String planId,
      String planName,
      String planVersion,
      String currency,
      String billingPeriod,
      BigDecimal price,
      BigDecimal setupFee,
      Integer revision,
      LocalDate effectiveDate,
      LocalDateTime createdAt) {}

  public record SubscriptionEventView(
      String id,
      String subscriptionId,
      String eventType,
      String oldSnapshotId,
      String newSnapshotId,
      String detail,
      LocalDate effectiveDate,
      LocalDateTime createdAt) {}

  public record SubscriptionView(
      SubscriptionDetails subscription,
      PriceSnapshotView snapshot,
      List<SubscriptionEventView> events) {}

  public record InvoiceSummary(
      String id,
      String subscriptionId,
      String customerId,
      String customerName,
      String customerEmail,
      String invoiceType,
      String status,
      String currency,
      String billingKey,
      String originalInvoiceId,
      String voidReason,
      LocalDate periodStart,
      LocalDate periodEnd,
      BigDecimal total,
      LocalDateTime createdAt,
      LocalDateTime confirmedAt,
      LocalDateTime voidedAt) {}

  public record InvoiceItemView(
      String id,
      String invoiceId,
      String subscriptionId,
      String snapshotId,
      String feeType,
      String description,
      LocalDate periodStart,
      LocalDate periodEnd,
      BigDecimal unitPrice,
      BigDecimal quantity,
      BigDecimal amount) {}

  public record InvoiceAdjustmentView(
      String id,
      String originalInvoiceId,
      String adjustmentInvoiceId,
      String reason,
      String adjustmentType,
      BigDecimal amount,
      LocalDateTime createdAt) {}

  public record InvoiceView(
      InvoiceSummary invoice,
      List<InvoiceItemView> items,
      List<InvoiceAdjustmentView> adjustments) {}

  public record ChangeResult(SubscriptionView subscription, InvoiceView adjustment) {}

  public record RunFailure(String subscriptionId, String code) {}

  public record RunResult(
      int processedSubscriptions, List<String> invoiceIds, List<RunFailure> failures) {}

  public record PlanView(
      String id,
      String name,
      String version,
      String currency,
      BigDecimal price,
      BigDecimal setupFee,
      String billingPeriod,
      boolean active) {}
}
