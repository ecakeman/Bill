package dev.billing.api;

import dev.billing.application.*;
import dev.billing.application.Models.*;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class BillingController {
  public record Response<T>(T data) {}

  private final BillingService billing;
  private final BillingRunner runner;

  public BillingController(BillingService billing, BillingRunner runner) {
    this.billing = billing;
    this.runner = runner;
  }

  @PostMapping("/subscriptions")
  public Response<SubscriptionView> create(
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody CreateSubscription command) {
    return new Response<>(billing.create(key, command));
  }

  @GetMapping("/subscriptions/{id}")
  public Response<SubscriptionView> subscription(@PathVariable String id) {
    return new Response<>(billing.subscription(id));
  }

  @PostMapping("/subscriptions/{id}/activate")
  public Response<SubscriptionView> activate(@PathVariable String id) {
    return new Response<>(billing.activate(id));
  }

  @PostMapping("/subscriptions/{id}/cancel")
  public Response<SubscriptionView> cancel(@PathVariable String id) {
    return new Response<>(billing.cancel(id));
  }

  @PostMapping("/subscriptions/{id}/plan-changes")
  public Response<ChangeResult> change(
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody ChangePlan command) {
    return new Response<>(billing.changePlan(id, key, command));
  }

  @PostMapping("/billing-runs")
  public Response<RunResult> run(@Valid @RequestBody RunBilling command) {
    return new Response<>(
        runner.run(command.throughDate(), command.limit() == null ? 100 : command.limit()));
  }

  @GetMapping("/invoices")
  public Response<List<Invoice>> invoices(
      @RequestParam String subscriptionId,
      @RequestParam(defaultValue = "200") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    return new Response<>(billing.invoices(subscriptionId, limit, offset));
  }

  @GetMapping("/invoices/{id}")
  public Response<InvoiceView> invoice(@PathVariable String id) {
    return new Response<>(billing.invoice(id));
  }

  @PostMapping("/invoices/{id}/confirm")
  public Response<InvoiceView> confirm(@PathVariable String id) {
    return new Response<>(billing.confirmInvoice(id));
  }

  @PostMapping("/invoices/{id}/void")
  public Response<InvoiceView> cancelInvoice(
      @PathVariable String id, @Valid @RequestBody Reason command) {
    return new Response<>(billing.voidInvoice(id, command.reason()));
  }

  @PostMapping("/invoices/{id}/adjustments")
  public Response<InvoiceView> adjust(
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody AdjustInvoice command) {
    return new Response<>(billing.adjustInvoice(id, key, command));
  }
}
