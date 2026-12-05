package dev.billing.api;

import dev.billing.application.Models;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Public JSON contract. Each factory explicitly selects the values exposed over HTTP. */
public final class Responses {
  private Responses() {}

  public record Response<T>(T data) {}

  public record SubscriptionResponse(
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
      LocalDateTime updatedAt) {
    static SubscriptionResponse from(Models.SubscriptionDetails value) {
      return new SubscriptionResponse(
          value.id(),
          value.customerId(),
          value.customerName(),
          value.customerEmail(),
          value.status(),
          value.currentSnapshotId(),
          value.anchorDate(),
          value.nextBillingDate(),
          value.cancelEffectiveDate(),
          value.nextPeriodIndex(),
          value.createdAt(),
          value.updatedAt());
    }
  }

  public record PriceSnapshotResponse(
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
      LocalDateTime createdAt) {
    static PriceSnapshotResponse from(Models.PriceSnapshotView value) {
      return new PriceSnapshotResponse(
          value.id(),
          value.subscriptionId(),
          value.planId(),
          value.planName(),
          value.planVersion(),
          value.currency(),
          value.billingPeriod(),
          value.price(),
          value.setupFee(),
          value.revision(),
          value.effectiveDate(),
          value.createdAt());
    }
  }

  public record SubscriptionEventResponse(
      String id,
      String subscriptionId,
      String eventType,
      String oldSnapshotId,
      String newSnapshotId,
      String detail,
      LocalDate effectiveDate,
      LocalDateTime createdAt) {
    static SubscriptionEventResponse from(Models.SubscriptionEventView value) {
      return new SubscriptionEventResponse(
          value.id(),
          value.subscriptionId(),
          value.eventType(),
          value.oldSnapshotId(),
          value.newSnapshotId(),
          value.detail(),
          value.effectiveDate(),
          value.createdAt());
    }
  }

  public record SubscriptionDetailResponse(
      SubscriptionResponse subscription,
      PriceSnapshotResponse snapshot,
      List<SubscriptionEventResponse> events) {
    static SubscriptionDetailResponse from(Models.SubscriptionView value) {
      return new SubscriptionDetailResponse(
          SubscriptionResponse.from(value.subscription()),
          PriceSnapshotResponse.from(value.snapshot()),
          value.events().stream().map(SubscriptionEventResponse::from).toList());
    }
  }

  public record InvoiceResponse(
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
      LocalDateTime voidedAt) {
    static InvoiceResponse from(Models.InvoiceSummary value) {
      return new InvoiceResponse(
          value.id(),
          value.subscriptionId(),
          value.customerId(),
          value.customerName(),
          value.customerEmail(),
          value.invoiceType(),
          value.status(),
          value.currency(),
          value.billingKey(),
          value.originalInvoiceId(),
          value.voidReason(),
          value.periodStart(),
          value.periodEnd(),
          value.total(),
          value.createdAt(),
          value.confirmedAt(),
          value.voidedAt());
    }
  }

  public record InvoiceItemResponse(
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
      BigDecimal amount) {
    static InvoiceItemResponse from(Models.InvoiceItemView value) {
      return new InvoiceItemResponse(
          value.id(),
          value.invoiceId(),
          value.subscriptionId(),
          value.snapshotId(),
          value.feeType(),
          value.description(),
          value.periodStart(),
          value.periodEnd(),
          value.unitPrice(),
          value.quantity(),
          value.amount());
    }
  }

  public record InvoiceAdjustmentResponse(
      String id,
      String originalInvoiceId,
      String adjustmentInvoiceId,
      String reason,
      String adjustmentType,
      BigDecimal amount,
      LocalDateTime createdAt) {
    static InvoiceAdjustmentResponse from(Models.InvoiceAdjustmentView value) {
      return new InvoiceAdjustmentResponse(
          value.id(),
          value.originalInvoiceId(),
          value.adjustmentInvoiceId(),
          value.reason(),
          value.adjustmentType(),
          value.amount(),
          value.createdAt());
    }
  }

  public record InvoiceDetailResponse(
      InvoiceResponse invoice,
      List<InvoiceItemResponse> items,
      List<InvoiceAdjustmentResponse> adjustments) {
    static InvoiceDetailResponse from(Models.InvoiceView value) {
      return new InvoiceDetailResponse(
          InvoiceResponse.from(value.invoice()),
          value.items().stream().map(InvoiceItemResponse::from).toList(),
          value.adjustments().stream().map(InvoiceAdjustmentResponse::from).toList());
    }
  }

  public record ChangePlanResponse(
      SubscriptionDetailResponse subscription, InvoiceDetailResponse adjustment) {
    static ChangePlanResponse from(Models.ChangeResult value) {
      return new ChangePlanResponse(
          SubscriptionDetailResponse.from(value.subscription()),
          InvoiceDetailResponse.from(value.adjustment()));
    }
  }

  public record RunFailureResponse(String subscriptionId, String code) {
    static RunFailureResponse from(Models.RunFailure value) {
      return new RunFailureResponse(value.subscriptionId(), value.code());
    }
  }

  public record RunBillingResponse(
      int processedSubscriptions, List<String> invoiceIds, List<RunFailureResponse> failures) {
    static RunBillingResponse from(Models.RunResult value) {
      return new RunBillingResponse(
          value.processedSubscriptions(),
          value.invoiceIds(),
          value.failures().stream().map(RunFailureResponse::from).toList());
    }
  }

  public record PlanResponse(
      String id,
      String name,
      String version,
      String currency,
      BigDecimal price,
      BigDecimal setupFee,
      String billingPeriod,
      boolean active) {
    static PlanResponse from(Models.PlanView value) {
      return new PlanResponse(
          value.id(),
          value.name(),
          value.version(),
          value.currency(),
          value.price(),
          value.setupFee(),
          value.billingPeriod(),
          value.active());
    }
  }
}
