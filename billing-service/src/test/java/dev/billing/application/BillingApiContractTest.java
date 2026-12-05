package dev.billing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.billing.api.BillingController;
import dev.billing.api.PlanQueryController;
import dev.billing.api.Responses;
import dev.billing.infrastructure.persistence.Rows;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;

class BillingApiContractTest {
  // Fixed public JSON keys also include nullable and previously implicit fields.
  private static final String SUBSCRIPTION =
      """
      {
        "subscription": {"id":"sub","customerId":"cus","customerName":"Jane","customerEmail":"j@example.test",
          "status":"ACTIVE","currentSnapshotId":"snap","anchorDate":"2024-01-31","nextBillingDate":"2024-02-29",
          "cancelEffectiveDate":null,"nextPeriodIndex":1,"createdAt":"2024-01-29T10:01:02","updatedAt":"2024-02-03T17:02:05"},
        "snapshot": {"id":"snap","subscriptionId":"sub","planId":"pro","planName":"Pro","planVersion":"v3",
          "currency":"CNY","billingPeriod":"MONTHLY","price":199.00,"setupFee":10.00,"revision":2,
          "effectiveDate":"2024-02-03","createdAt":"2024-02-03T17:02:04"},
        "events": [{"id":"event","subscriptionId":"sub","eventType":"PLAN_CHANGED","oldSnapshotId":"old",
          "newSnapshotId":"snap","detail":"Adjustment invoice adj","effectiveDate":"2024-02-03","createdAt":"2024-02-03T17:02:05"}]
      }
      """;

  private static final String INVOICE =
      """
      {
        "invoice":{"id":"inv","subscriptionId":"sub","customerId":"cus","customerName":"Jane","customerEmail":"j@example.test",
          "invoiceType":"PERIODIC","status":"CONFIRMED","currency":"CNY","billingKey":"sub:2024-01-31","originalInvoiceId":null,
          "voidReason":null,"periodStart":"2024-01-31","periodEnd":"2024-02-29","total":99.00,"createdAt":"2024-01-31T16:01:00",
          "confirmedAt":"2024-02-01T17:05:02","voidedAt":null},
        "items":[{"id":"item","invoiceId":"inv","subscriptionId":"sub","snapshotId":"old","feeType":"RECURRING",
          "description":"Basic","periodStart":"2024-01-31","periodEnd":"2024-02-29","unitPrice":99.00,"quantity":1,"amount":99.00}],
        "adjustments":[{"id":"relation","originalInvoiceId":"inv","adjustmentInvoiceId":"adj","reason":"Plan change",
          "adjustmentType":"PRORATION","amount":89.66,"createdAt":"2024-02-03T17:02:04"}]
      }
      """;

  private final ObjectMapper json =
      Jackson2ObjectMapperBuilder.json()
          .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .build();
  private final SubscriptionApplicationService subscriptions =
      mock(SubscriptionApplicationService.class);
  private final PlanChangeApplicationService changes = mock(PlanChangeApplicationService.class);
  private final InvoiceApplicationService invoices = mock(InvoiceApplicationService.class);
  private final BillingRunner runner = mock(BillingRunner.class);
  private final CatalogQueryService catalog = mock(CatalogQueryService.class);
  private final MockMvc http =
      MockMvcBuilders.standaloneSetup(
              new BillingController(subscriptions, changes, invoices, runner),
              new PlanQueryController(catalog))
          .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
          .build();

  @Test
  void subscriptionIncludesEveryPriceAndAuditField() throws Exception {
    when(subscriptions.subscription("sub")).thenReturn(subscription());
    assertData(get("/api/subscriptions/sub"), json.readTree(SUBSCRIPTION));
  }

  @Test
  void invoicePageContainsHeadersAndInvoiceDetailIncludesLinesAndRelationships() throws Exception {
    var view = invoice();
    when(invoices.invoice("inv")).thenReturn(view);
    when(invoices.invoices("sub", 200, 0)).thenReturn(List.of(view.invoice()));
    JsonNode expected = json.readTree(INVOICE);
    assertData(get("/api/invoices/inv"), expected);
    assertData(
        get("/api/invoices").param("subscriptionId", "sub"),
        json.createArrayNode().add(expected.get("invoice")));
  }

  @Test
  void planChangePreservesBothNestedDetailObjects() throws Exception {
    when(changes.changePlan("sub", "key", new Models.ChangePlan("pro")))
        .thenReturn(new Models.ChangeResult(subscription(), invoice()));
    var expected = json.createObjectNode();
    expected.set("subscription", json.readTree(SUBSCRIPTION));
    expected.set("adjustment", json.readTree(INVOICE));
    assertData(
        post("/api/subscriptions/sub/plan-changes")
            .header("Idempotency-Key", "key")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"planId\":\"pro\"}"),
        expected);
  }

  @Test
  void catalogAndRunKeepPublicValuesAndEnvelope() throws Exception {
    when(catalog.plan("pro"))
        .thenReturn(
            new Models.PlanView(
                "pro",
                "Pro",
                "v3",
                "CNY",
                new BigDecimal("199.00"),
                BigDecimal.ZERO,
                "MONTHLY",
                true));
    when(runner.run(LocalDate.of(2024, 2, 1), 100))
        .thenReturn(
            new Models.RunResult(
                2, List.of("inv"), List.of(new Models.RunFailure("sub2", "STATE_CONFLICT"))));
    assertData(
        get("/api/plans/pro"),
        json.readTree(
            """
            {"id":"pro","name":"Pro","version":"v3","currency":"CNY","price":199.00,"setupFee":0,"billingPeriod":"MONTHLY","active":true}
            """));
    assertData(
        post("/api/billing-runs")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"throughDate\":\"2024-02-01\"}"),
        json.readTree(
            """
            {"processedSubscriptions":2,"invoiceIds":["inv"],"failures":[{"subscriptionId":"sub2","code":"STATE_CONFLICT"}]}
            """));
  }

  @Test
  void controllerReturnTypesAndNestedResponseFieldsAreIndependentOfPersistenceAndFeign() {
    for (Class<?> controller : List.of(BillingController.class, PlanQueryController.class)) {
      for (var method : controller.getDeclaredMethods()) {
        if (AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class)) {
          assertEquals(Responses.Response.class, method.getReturnType());
          assertThat(method.getGenericReturnType().getTypeName())
              .as("%s return value", method.getName())
              .doesNotContain("dev.billing.infrastructure", "dev.billing.application");
        }
      }
    }
    for (Class<?> owner : List.of(Responses.class, Models.class)) {
      for (Class<?> dto : owner.getDeclaredClasses()) {
        for (var field : dto.getRecordComponents()) {
          String type = field.getGenericType().getTypeName();
          assertThat(type)
              .as("%s.%s", dto.getSimpleName(), field.getName())
              .doesNotContain("dev.billing.infrastructure");
          if (owner == Responses.class) assertThat(type).doesNotContain("dev.billing.application");
        }
      }
    }
  }

  private Models.SubscriptionView subscription() throws Exception {
    JsonNode tree = json.readTree(SUBSCRIPTION);
    return BillingViews.subscriptionView(
        json.treeToValue(tree.get("subscription"), Rows.Subscription.class),
        json.treeToValue(tree.get("snapshot"), Rows.PriceSnapshot.class),
        List.of(json.treeToValue(tree.get("events").get(0), Rows.SubscriptionEvent.class)));
  }

  private Models.InvoiceView invoice() throws Exception {
    JsonNode tree = json.readTree(INVOICE);
    return BillingViews.invoiceView(
        json.treeToValue(tree.get("invoice"), Rows.Invoice.class),
        List.of(json.treeToValue(tree.get("items").get(0), Rows.InvoiceItem.class)),
        List.of(json.treeToValue(tree.get("adjustments").get(0), Rows.InvoiceAdjustment.class)));
  }

  private void assertData(RequestBuilder request, JsonNode expected) throws Exception {
    String body =
        http.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertEquals(json.createObjectNode().set("data", expected), json.readTree(body));
  }
}
