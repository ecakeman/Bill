package dev.billing.application;

import dev.billing.infrastructure.persistence.Rows.*;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public final class Models {
  private Models() {}

  public record CreateSubscription(
      @NotBlank @Size(max = 64) String customerId,
      @NotBlank @Size(max = 64) String planId,
      @NotNull LocalDate startDate) {}

  public record ChangePlan(@NotBlank @Size(max = 64) String planId) {}

  public record AdjustInvoice(
      @NotNull @Digits(integer = 10, fraction = 2) BigDecimal amount,
      @NotBlank @Size(max = 500) String reason) {}

  public record Reason(@NotBlank @Size(max = 500) String reason) {}

  public record RunBilling(@NotNull LocalDate throughDate, @Min(1) @Max(200) Integer limit) {}

  public record SubscriptionView(
      Subscription subscription, PriceSnapshot snapshot, List<SubscriptionEvent> events) {}

  public record InvoiceView(
      Invoice invoice, List<InvoiceItem> items, List<InvoiceAdjustment> adjustments) {}

  public record ChangeResult(SubscriptionView subscription, InvoiceView adjustment) {}

  public record RunFailure(String subscriptionId, String code) {}

  public record RunResult(
      int processedSubscriptions, List<String> invoiceIds, List<RunFailure> failures) {}
}
