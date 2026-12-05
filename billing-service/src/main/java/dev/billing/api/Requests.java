package dev.billing.api;

import dev.billing.application.Models.AdjustInvoice;
import dev.billing.application.Models.ChangePlan;
import dev.billing.application.Models.CreateSubscription;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;

public final class Requests {
  private Requests() {}

  public record CreateSubscriptionRequest(
      @NotBlank @Size(max = 64) String customerId,
      @NotBlank @Size(max = 64) String planId,
      @NotNull LocalDate startDate) {
    CreateSubscription toCommand() {
      return new CreateSubscription(customerId, planId, startDate);
    }
  }

  public record ChangePlanRequest(@NotBlank @Size(max = 64) String planId) {
    ChangePlan toCommand() {
      return new ChangePlan(planId);
    }
  }

  public record AdjustInvoiceRequest(
      @NotNull @Digits(integer = 10, fraction = 2) BigDecimal amount,
      @NotBlank @Size(max = 500) String reason) {
    AdjustInvoice toCommand() {
      return new AdjustInvoice(amount, reason);
    }
  }

  public record VoidInvoiceRequest(@NotBlank @Size(max = 500) String reason) {}

  public record RunBillingRequest(
      @NotNull LocalDate throughDate, @Min(1) @Max(200) Integer limit) {}
}
