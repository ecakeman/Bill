package dev.billing.application;

import dev.billing.application.Models.InvoiceAdjustmentView;
import dev.billing.application.Models.InvoiceItemView;
import dev.billing.application.Models.InvoiceSummary;
import dev.billing.application.Models.InvoiceView;
import dev.billing.application.Models.PriceSnapshotView;
import dev.billing.application.Models.SubscriptionDetails;
import dev.billing.application.Models.SubscriptionEventView;
import dev.billing.application.Models.SubscriptionView;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import dev.billing.infrastructure.persistence.Rows.InvoiceAdjustment;
import dev.billing.infrastructure.persistence.Rows.InvoiceItem;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.Rows.SubscriptionEvent;
import java.util.List;

/** Projects persistence rows into values owned by the application. */
final class BillingViews {
  private BillingViews() {}

  static SubscriptionView subscriptionView(
      Subscription row, PriceSnapshot snapshot, List<SubscriptionEvent> events) {
    var details =
        new SubscriptionDetails(
            row.id,
            row.customerId,
            row.customerName,
            row.customerEmail,
            row.status,
            row.currentSnapshotId,
            row.anchorDate,
            row.nextBillingDate,
            row.cancelEffectiveDate,
            row.nextPeriodIndex,
            row.createdAt,
            row.updatedAt);
    return new SubscriptionView(
        details, snapshotView(snapshot), events.stream().map(BillingViews::eventView).toList());
  }

  private static PriceSnapshotView snapshotView(PriceSnapshot row) {
    return new PriceSnapshotView(
        row.id,
        row.subscriptionId,
        row.planId,
        row.planName,
        row.planVersion,
        row.currency,
        row.billingPeriod,
        row.price,
        row.setupFee,
        row.revision,
        row.effectiveDate,
        row.createdAt);
  }

  private static SubscriptionEventView eventView(SubscriptionEvent row) {
    return new SubscriptionEventView(
        row.id,
        row.subscriptionId,
        row.eventType,
        row.oldSnapshotId,
        row.newSnapshotId,
        row.detail,
        row.effectiveDate,
        row.createdAt);
  }

  static InvoiceView invoiceView(
      Invoice row, List<InvoiceItem> items, List<InvoiceAdjustment> adjustments) {
    return new InvoiceView(
        invoiceSummary(row),
        items.stream().map(BillingViews::itemView).toList(),
        adjustments.stream().map(BillingViews::adjustmentView).toList());
  }

  static InvoiceSummary invoiceSummary(Invoice row) {
    return new InvoiceSummary(
        row.id,
        row.subscriptionId,
        row.customerId,
        row.customerName,
        row.customerEmail,
        row.invoiceType,
        row.status,
        row.currency,
        row.billingKey,
        row.originalInvoiceId,
        row.voidReason,
        row.periodStart,
        row.periodEnd,
        row.total,
        row.createdAt,
        row.confirmedAt,
        row.voidedAt);
  }

  private static InvoiceItemView itemView(InvoiceItem row) {
    return new InvoiceItemView(
        row.id,
        row.invoiceId,
        row.subscriptionId,
        row.snapshotId,
        row.feeType,
        row.description,
        row.periodStart,
        row.periodEnd,
        row.unitPrice,
        row.quantity,
        row.amount);
  }

  private static InvoiceAdjustmentView adjustmentView(InvoiceAdjustment row) {
    return new InvoiceAdjustmentView(
        row.id,
        row.originalInvoiceId,
        row.adjustmentInvoiceId,
        row.reason,
        row.adjustmentType,
        row.amount,
        row.createdAt);
  }
}
