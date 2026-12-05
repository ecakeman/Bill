package dev.billing.api;

import dev.billing.api.Requests.AdjustInvoiceRequest;
import dev.billing.api.Requests.ChangePlanRequest;
import dev.billing.api.Requests.CreateSubscriptionRequest;
import dev.billing.api.Requests.RunBillingRequest;
import dev.billing.api.Requests.VoidInvoiceRequest;
import dev.billing.api.Responses.ChangePlanResponse;
import dev.billing.api.Responses.InvoiceDetailResponse;
import dev.billing.api.Responses.InvoiceResponse;
import dev.billing.api.Responses.Response;
import dev.billing.api.Responses.RunBillingResponse;
import dev.billing.api.Responses.SubscriptionDetailResponse;
import dev.billing.application.BillingRunner;
import dev.billing.application.InvoiceApplicationService;
import dev.billing.application.PlanChangeApplicationService;
import dev.billing.application.SubscriptionApplicationService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class BillingController {
  private final SubscriptionApplicationService subscriptions;
  private final PlanChangeApplicationService planChanges;
  private final InvoiceApplicationService invoices;
  private final BillingRunner runner;

  public BillingController(
      SubscriptionApplicationService subscriptions,
      PlanChangeApplicationService planChanges,
      InvoiceApplicationService invoices,
      BillingRunner runner) {
    this.subscriptions = subscriptions;
    this.planChanges = planChanges;
    this.invoices = invoices;
    this.runner = runner;
  }

  @PostMapping("/subscriptions")
  public Response<SubscriptionDetailResponse> create(
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody CreateSubscriptionRequest request) {
    return new Response<>(
        SubscriptionDetailResponse.from(subscriptions.create(key, request.toCommand())));
  }

  @GetMapping("/subscriptions/{id}")
  public Response<SubscriptionDetailResponse> subscription(@PathVariable String id) {
    return new Response<>(SubscriptionDetailResponse.from(subscriptions.subscription(id)));
  }

  @PostMapping("/subscriptions/{id}/activate")
  public Response<SubscriptionDetailResponse> activate(@PathVariable String id) {
    return new Response<>(SubscriptionDetailResponse.from(subscriptions.activate(id)));
  }

  @PostMapping("/subscriptions/{id}/cancel")
  public Response<SubscriptionDetailResponse> cancel(@PathVariable String id) {
    return new Response<>(SubscriptionDetailResponse.from(subscriptions.cancel(id)));
  }

  @PostMapping("/subscriptions/{id}/plan-changes")
  public Response<ChangePlanResponse> change(
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody ChangePlanRequest request) {
    return new Response<>(
        ChangePlanResponse.from(planChanges.changePlan(id, key, request.toCommand())));
  }

  @PostMapping("/billing-runs")
  public Response<RunBillingResponse> run(@Valid @RequestBody RunBillingRequest request) {
    int limit = request.limit() == null ? 100 : request.limit();
    return new Response<>(RunBillingResponse.from(runner.run(request.throughDate(), limit)));
  }

  @GetMapping("/invoices")
  public Response<List<InvoiceResponse>> invoices(
      @RequestParam String subscriptionId,
      @RequestParam(defaultValue = "200") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    return new Response<>(
        invoices.invoices(subscriptionId, limit, offset).stream()
            .map(InvoiceResponse::from)
            .toList());
  }

  @GetMapping("/invoices/{id}")
  public Response<InvoiceDetailResponse> invoice(@PathVariable String id) {
    return new Response<>(InvoiceDetailResponse.from(invoices.invoice(id)));
  }

  @PostMapping("/invoices/{id}/confirm")
  public Response<InvoiceDetailResponse> confirm(@PathVariable String id) {
    return new Response<>(InvoiceDetailResponse.from(invoices.confirmInvoice(id)));
  }

  @PostMapping("/invoices/{id}/void")
  public Response<InvoiceDetailResponse> cancelInvoice(
      @PathVariable String id, @Valid @RequestBody VoidInvoiceRequest request) {
    return new Response<>(InvoiceDetailResponse.from(invoices.voidInvoice(id, request.reason())));
  }

  @PostMapping("/invoices/{id}/adjustments")
  public Response<InvoiceDetailResponse> adjust(
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody AdjustInvoiceRequest request) {
    return new Response<>(
        InvoiceDetailResponse.from(invoices.adjustInvoice(id, key, request.toCommand())));
  }
}
