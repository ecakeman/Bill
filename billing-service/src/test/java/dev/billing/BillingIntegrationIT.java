package dev.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import dev.billing.application.BillingException;
import dev.billing.application.BillingService;
import dev.billing.application.Models.AdjustInvoice;
import dev.billing.application.Models.ChangePlan;
import dev.billing.application.Models.CreateSubscription;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Customer;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real MySQL/Flyway/transaction coverage; only remote references and wall-clock time are replaced.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "spring.config.import=", "spring.cloud.nacos.discovery.enabled=false",
      "spring.cloud.nacos.config.enabled=false",
          "spring.cloud.nacos.config.import-check.enabled=false",
      "spring.cloud.discovery.enabled=false", "billing.scheduler.enabled=false"
    })
@Testcontainers
class BillingIntegrationIT {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final LocalDate TODAY = LocalDate.of(2024, 2, 15);

  @Container
  static final MySQLContainer<?> MYSQL =
      new MySQLContainer<>("mysql:8.0.42").withDatabaseName("billing");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
    properties.add("spring.datasource.username", MYSQL::getUsername);
    properties.add("spring.datasource.password", MYSQL::getPassword);
  }

  @Autowired BillingService service;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean ReferenceGateway references;
  @MockitoBean Clock clock;

  @BeforeEach
  void referenceFacts() {
    today(TODAY);
    when(references.customer(anyString()))
        .thenAnswer(
            invocation ->
                new Customer(
                    invocation.getArgument(0),
                    "Billing Test Customer",
                    "customer@example.test",
                    true));
    when(references.plan("basic")).thenReturn(plan("basic", "99.00", "10.00"));
    when(references.plan("pro")).thenReturn(plan("pro", "199.00", "30.00"));
    when(references.plan("lite")).thenReturn(plan("lite", "49.00", "0.00"));
  }

  @Test
  void createIsPendingAndSameKeyReturnsOriginalButDifferentRequestConflicts() {
    String key = key();
    var request = new CreateSubscription("customer-1", "basic", LocalDate.of(2024, 1, 31));
    var created = service.create(key, request);
    String id = created.subscription().id;

    assertEquals("PENDING", created.subscription().status);
    assertEquals(new BigDecimal("99.00"), created.snapshot().price);
    assertEquals("basic-v1", created.snapshot().planVersion);
    assertEquals(id, service.create(key, request).subscription().id);
    assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE id = ?", id));
    assertEquals(1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
    assertEquals(
        1, count("SELECT COUNT(*) FROM subscription_events WHERE subscription_id = ?", id));
    assertTrue(service.billSubscription(id, TODAY).isEmpty());
    assertTrue(service.invoices(id).isEmpty());

    var conflict =
        assertThrows(
            BillingException.class,
            () ->
                service.create(
                    key, new CreateSubscription("customer-1", "pro", LocalDate.of(2024, 1, 31))));
    assertEquals(409, conflict.status());
  }

  @Test
  void concurrentSameRequestCommitsOneSubscriptionAndOneSnapshot() throws Exception {
    String key = key();
    var request = new CreateSubscription("customer-1", "basic", LocalDate.of(2024, 1, 31));

    List<String> ids = concurrently(6, () -> service.create(key, request).subscription().id);

    assertEquals(1, ids.stream().distinct().count());
    assertEquals(
        1, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", key));
    assertEquals(
        1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", ids.getFirst()));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM subscription_events WHERE subscription_id = ?", ids.getFirst()));
  }

  @Test
  void activationAndHistoricalMonthEndBillingChargeSetupOnlyOnce() {
    String id = create(LocalDate.of(2023, 12, 31));
    service.activate(id);
    service.activate(id);
    List<String> generated = service.billSubscription(id, TODAY);
    List<Invoice> invoices = periodic(id);

    assertEquals(2, generated.size());
    assertEquals(2, invoices.size());
    assertEquals(LocalDate.of(2023, 12, 31), invoices.get(0).periodStart);
    assertEquals(LocalDate.of(2024, 1, 31), invoices.get(0).periodEnd);
    assertEquals(LocalDate.of(2024, 1, 31), invoices.get(1).periodStart);
    assertEquals(LocalDate.of(2024, 2, 29), invoices.get(1).periodEnd);
    assertEquals(new BigDecimal("109.00"), invoices.get(0).total);
    assertEquals(new BigDecimal("99.00"), invoices.get(1).total);
    assertEquals(2, service.invoice(invoices.get(0).id).items().size());
    assertEquals(1, service.invoice(invoices.get(1).id).items().size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertEquals(2, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id = ?", id));
    assertTrue(service.billSubscription(id, TODAY).isEmpty());
    assertEquals(2, periodic(id).size());
  }

  @Test
  void concurrentBillingCreatesOneInvoicePerPeriodAndAdvancesOnce() throws Exception {
    String id = create(LocalDate.of(2023, 12, 31));
    service.activate(id);

    List<List<String>> results = concurrently(6, () -> service.billSubscription(id, TODAY));

    assertEquals(2, results.stream().mapToInt(List::size).sum());
    assertEquals(2, periodic(id).size());
    assertEquals(2, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id = ?", id));
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT next_period_index FROM subscriptions WHERE id = ?", Integer.class, id));
  }

  @Test
  void catalogPriceChangesCannotChangeExistingSubscriptionOrHistoricalInvoice() {
    String id = create(LocalDate.of(2024, 1, 31));
    when(references.plan("basic"))
        .thenReturn(
            new Plan(
                "basic",
                "Basic",
                "basic-v2",
                "CNY",
                new BigDecimal("999.00"),
                new BigDecimal("100.00"),
                "MONTHLY",
                true));
    service.activate(id);
    service.billSubscription(id, TODAY);

    var invoice = periodic(id).getFirst();
    assertEquals(new BigDecimal("109.00"), invoice.total);
    assertEquals(
        new BigDecimal("99.00"),
        jdbc.queryForObject(
            "SELECT price FROM price_snapshots WHERE subscription_id = ?", BigDecimal.class, id));
    assertEquals(
        "basic-v1",
        jdbc.queryForObject(
            "SELECT plan_version FROM price_snapshots WHERE subscription_id = ?",
            String.class,
            id));
  }

  @Test
  void sameDayUpgradeAndDowngradeHaveIndependentAdjustmentsAndLatestPriceWinsNextCycle() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.billSubscription(id, TODAY);
    Invoice original = periodic(id).getFirst();
    service.confirmInvoice(original.id);
    Map<String, Object> originalRow = invoiceRow(original.id);
    List<Map<String, Object>> originalItems = itemRows(original.id);

    String upgradeKey = key();
    service.changePlan(id, upgradeKey, new ChangePlan("pro"));
    service.changePlan(id, upgradeKey, new ChangePlan("pro"));
    List<Invoice> firstChanges = adjustments(id);
    assertEquals(1, firstChanges.size());
    assertEquals(new BigDecimal("48.28"), firstChanges.getFirst().total);
    assertEquals(original.id, firstChanges.getFirst().originalInvoiceId);
    service.confirmInvoice(firstChanges.getFirst().id);

    service.changePlan(id, key(), new ChangePlan("lite"));
    List<Invoice> changes = adjustments(id);
    assertEquals(2, changes.size());
    assertTrue(
        changes.stream().anyMatch(invoice -> new BigDecimal("-72.42").equals(invoice.total)));
    assertEquals(3, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM invoice_adjustments WHERE original_invoice_id = ?", original.id));
    assertEquals(originalRow, invoiceRow(original.id));
    assertEquals(originalItems, itemRows(original.id));

    today(LocalDate.of(2024, 3, 1));
    service.billSubscription(id, LocalDate.of(2024, 3, 1));
    Invoice next = periodic(id).getLast();
    assertEquals(LocalDate.of(2024, 2, 29), next.periodStart);
    assertEquals(LocalDate.of(2024, 3, 31), next.periodEnd);
    assertEquals(new BigDecimal("49.00"), next.total);
    assertEquals(1, service.invoice(next.id).items().size());
  }

  @Test
  void sameDayPlanRoundTripHasExactlyZeroNetProrationAfterCumulativeRounding() {
    String id = active(LocalDate.of(2024, 1, 31));
    when(references.plan("enterprise")).thenReturn(plan("enterprise", "299.00", "0.00"));

    service.changePlan(id, key(), new ChangePlan("enterprise"));
    service.changePlan(id, key(), new ChangePlan("pro"));
    service.changePlan(id, key(), new ChangePlan("basic"));

    var charges = adjustments(id);
    assertEquals(3, charges.size());
    assertEquals(
        new BigDecimal("0.00"),
        charges.stream()
            .map(invoice -> invoice.total)
            .reduce(new BigDecimal("0.00"), BigDecimal::add));
    assertTrue(charges.stream().anyMatch(invoice -> new BigDecimal("96.55").equals(invoice.total)));
    assertTrue(
        charges.stream().anyMatch(invoice -> new BigDecimal("-48.27").equals(invoice.total)));
    assertTrue(
        charges.stream().anyMatch(invoice -> new BigDecimal("-48.28").equals(invoice.total)));
    assertEquals("basic", service.subscription(id).snapshot().planId);
  }

  @Test
  void crossingMidnightDuringPlanChangeKeepsOneBusinessDateForTheWholeOperation() {
    String id = active(LocalDate.of(2024, 1, 31));
    Instant before = LocalDate.of(2024, 2, 28).atTime(23, 59, 59).atZone(ZONE).toInstant();
    Instant after = before.plusSeconds(2);
    when(clock.instant()).thenReturn(before, after);

    var changed = service.changePlan(id, key(), new ChangePlan("pro"));

    assertEquals(LocalDate.of(2024, 2, 28), changed.subscription().snapshot().effectiveDate);
    assertEquals(LocalDate.of(2024, 2, 28), changed.adjustment().invoice().periodStart);
    assertEquals(LocalDate.of(2024, 2, 29), changed.adjustment().invoice().periodEnd);
    assertEquals(new BigDecimal("3.45"), changed.adjustment().invoice().total);
    assertEquals(1, periodic(id).size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertTrue(
        changed.subscription().events().stream()
            .filter(event -> "PLAN_CHANGED".equals(event.eventType))
            .allMatch(event -> LocalDate.of(2024, 2, 28).equals(event.effectiveDate)));
  }

  @Test
  void adjustmentCannotBeConfirmedBeforeOriginalAndPreventsVoidingItsDraftOriginal() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.changePlan(id, key(), new ChangePlan("pro"));
    Invoice original = periodic(id).getFirst();
    Invoice adjustment = adjustments(id).getFirst();

    assertEquals("DRAFT", original.status);
    assertEquals(
        409,
        assertThrows(BillingException.class, () -> service.confirmInvoice(adjustment.id)).status());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> service.voidInvoice(original.id, "Cannot leave an orphan adjustment"))
            .status());
    service.confirmInvoice(original.id);
    service.confirmInvoice(adjustment.id);
    assertEquals("CONFIRMED", service.invoice(adjustment.id).invoice().status);
  }

  @Test
  void concurrentPlanChangeAndVoidObserveAdjustmentCommittedWhileVoidWaitedForSubscriptionLock()
      throws Exception {
    String id = active(LocalDate.of(2024, 1, 31));
    service.billSubscription(id, TODAY);
    Invoice original = periodic(id).getFirst();
    var changeHasSubscriptionLock = new CountDownLatch(1);
    var allowChangeToFinish = new CountDownLatch(1);
    when(references.plan("pro"))
        .thenAnswer(
            invocation -> {
              changeHasSubscriptionLock.countDown();
              assertTrue(allowChangeToFinish.await(10, TimeUnit.SECONDS));
              return plan("pro", "199.00", "30.00");
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var change = executor.submit(() -> service.changePlan(id, key(), new ChangePlan("pro")));
      assertTrue(changeHasSubscriptionLock.await(10, TimeUnit.SECONDS));
      var voidAttempt =
          executor.submit(
              () ->
                  assertThrows(
                      BillingException.class,
                      () -> service.voidInvoice(original.id, "Race with plan change")));
      try {
        awaitSubscriptionLockWait(id);
      } finally {
        allowChangeToFinish.countDown();
      }
      change.get(20, TimeUnit.SECONDS);
      assertEquals(409, voidAttempt.get(20, TimeUnit.SECONDS).status());
    } finally {
      allowChangeToFinish.countDown();
    }

    assertEquals("DRAFT", service.invoice(original.id).invoice().status);
    assertEquals(1, adjustments(id).size());
    service.confirmInvoice(original.id);
    service.confirmInvoice(adjustments(id).getFirst().id);
  }

  @Test
  void confirmedInvoiceStaysUnchangedAndManualCreditIsSeparateAndIdempotent() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.billSubscription(id, TODAY);
    Invoice original = periodic(id).getFirst();
    String adjustmentKey = key();
    var correction = new AdjustInvoice(new BigDecimal("-5.00"), "Correct setup fee");

    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> service.adjustInvoice(original.id, adjustmentKey, correction))
            .status());
    assertEquals(
        0,
        count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", adjustmentKey));
    service.confirmInvoice(original.id);
    Map<String, Object> originalRow = invoiceRow(original.id);
    List<Map<String, Object>> originalItems = itemRows(original.id);
    service.confirmInvoice(original.id);
    assertEquals(
        409,
        assertThrows(
                BillingException.class, () -> service.voidInvoice(original.id, "Late correction"))
            .status());

    service.adjustInvoice(original.id, adjustmentKey, correction);
    service.adjustInvoice(original.id, adjustmentKey, correction);
    assertEquals(1, adjustments(id).size());
    Invoice credit = adjustments(id).getFirst();
    assertEquals(new BigDecimal("-5.00"), credit.total);
    assertEquals(original.id, credit.originalInvoiceId);
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () ->
                    service.adjustInvoice(
                        original.id,
                        adjustmentKey,
                        new AdjustInvoice(new BigDecimal("-6.00"), "Different correction")))
            .status());
    service.confirmInvoice(credit.id);
    assertEquals(originalRow, invoiceRow(original.id));
    assertEquals(originalItems, itemRows(original.id));
  }

  @Test
  void voidedDraftIsNotReissuedForSamePeriodAndCannotBeConfirmed() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.billSubscription(id, TODAY);
    Invoice original = periodic(id).getFirst();

    service.voidInvoice(original.id, "Draft rejected");
    service.voidInvoice(original.id, "Draft rejected");
    assertEquals("VOID", service.invoice(original.id).invoice().status);
    assertEquals(
        409,
        assertThrows(BillingException.class, () -> service.confirmInvoice(original.id)).status());
    assertTrue(service.billSubscription(id, TODAY).isEmpty());
    assertEquals(1, periodic(id).size());
    assertEquals(
        409,
        assertThrows(
                BillingException.class, () -> service.changePlan(id, key(), new ChangePlan("pro")))
            .status());
  }

  @Test
  void maximumLengthVoidReasonIsAcceptedAndPreservedWithAuditEvent() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.billSubscription(id, TODAY);
    Invoice original = periodic(id).getFirst();
    String reason = "原因".repeat(250);

    var result = service.voidInvoice(original.id, reason);

    assertEquals("VOID", result.invoice().status);
    assertEquals(reason, result.invoice().voidReason);
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM subscription_events WHERE subscription_id = ? AND"
                + " event_type='INVOICE_VOIDED'",
            id));
  }

  @Test
  void activeCancellationStopsAtCurrentPeriodEndWithoutRefundOrExtraPeriod() {
    String id = active(LocalDate.of(2024, 1, 31));
    service.cancel(id);
    service.cancel(id);

    assertEquals(LocalDate.of(2024, 2, 29), date(id, "cancel_effective_date"));
    assertEquals(1, periodic(id).size());
    assertEquals(new BigDecimal("109.00"), periodic(id).getFirst().total);
    assertTrue(adjustments(id).isEmpty());
    assertEquals(
        409,
        assertThrows(
                BillingException.class, () -> service.changePlan(id, key(), new ChangePlan("pro")))
            .status());

    today(LocalDate.of(2024, 3, 31));
    assertTrue(service.billSubscription(id, LocalDate.of(2024, 3, 31)).isEmpty());
    assertEquals(1, periodic(id).size());
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, id));
  }

  @Test
  void pendingAndFutureActiveSubscriptionsCancelWithoutCharging() {
    String pending = create(LocalDate.of(2024, 1, 31));
    service.cancel(pending);
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject(
            "SELECT status FROM subscriptions WHERE id = ?", String.class, pending));
    assertTrue(service.invoices(pending).isEmpty());
    assertEquals(
        409, assertThrows(BillingException.class, () -> service.activate(pending)).status());

    String future = active(LocalDate.of(2024, 3, 31));
    service.cancel(future);
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, future));
    today(LocalDate.of(2024, 4, 1));
    assertTrue(service.billSubscription(future, LocalDate.of(2024, 4, 1)).isEmpty());
    assertTrue(service.invoices(future).isEmpty());
  }

  @Test
  void cancellingOnStartDayHasSameChargeAndBoundaryBeforeOrAfterScheduledBilling() {
    String cancelledBeforeScheduler = active(TODAY);
    String cancelledAfterScheduler = active(TODAY);

    service.cancel(cancelledBeforeScheduler);
    service.billSubscription(cancelledAfterScheduler, TODAY);
    service.cancel(cancelledAfterScheduler);

    for (String id : List.of(cancelledBeforeScheduler, cancelledAfterScheduler)) {
      assertEquals(LocalDate.of(2024, 3, 15), date(id, "cancel_effective_date"));
      assertEquals(1, periodic(id).size());
      assertEquals(new BigDecimal("109.00"), periodic(id).getFirst().total);
      assertEquals(
          "ACTIVE",
          jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, id));
      assertTrue(service.billSubscription(id, TODAY).isEmpty());
    }
  }

  @Test
  void remoteFailureRollsBackIdempotencyReservationAndRetryCanUseSameKey() {
    String key = key();
    var request = new CreateSubscription("outage-customer", "basic", TODAY);
    when(references.customer("outage-customer"))
        .thenThrow(new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Customer unavailable"))
        .thenReturn(
            new Customer("outage-customer", "Recovered Customer", "recovered@example.test", true));

    assertEquals(
        503, assertThrows(BillingException.class, () -> service.create(key, request)).status());
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", key));
    assertEquals(
        0, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id = ?", "outage-customer"));
    String id = service.create(key, request).subscription().id;
    assertNotNull(id);
    assertEquals(
        1, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id = ?", "outage-customer"));
    assertEquals(1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
  }

  @Test
  void databaseRejectionAfterSubscriptionInsertRollsBackAllRowsAndAllowsRetry() {
    String key = key();
    String planId = "invalid-plan-" + UUID.randomUUID();
    String customerId = "db-rollback-" + UUID.randomUUID();
    when(references.plan(planId))
        .thenReturn(
            new Plan(
                planId,
                "x".repeat(201),
                "v1",
                "CNY",
                new BigDecimal("99.00"),
                BigDecimal.ZERO,
                "MONTHLY",
                true));
    var request = new CreateSubscription(customerId, planId, TODAY);

    assertThrows(RuntimeException.class, () -> service.create(key, request));
    assertEquals(0, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id = ?", customerId));
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", key));

    when(references.plan(planId)).thenReturn(plan(planId, "99.00", "0.00"));
    String id = service.create(key, request).subscription().id;
    assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE id = ?", id));
    assertEquals(1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
  }

  @Test
  void billingRunCannotGenerateFutureInvoices() {
    String id = active(TODAY);

    assertThrows(BillingException.class, () -> service.billSubscription(id, TODAY.plusDays(1)));
    assertTrue(service.invoices(id).isEmpty());
  }

  @Test
  void catchUpIsBoundedAndCannotChangePriceUntilHistoricalPeriodsAreCompleted() {
    String id = active(LocalDate.of(2000, 1, 31));
    String changeKey = key();
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> service.changePlan(id, changeKey, new ChangePlan("pro")))
            .status());
    assertEquals(0, count("SELECT COUNT(*) FROM invoices WHERE subscription_id = ?", id));
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", changeKey));

    assertEquals(120, service.billSubscription(id, TODAY).size());
    assertEquals(
        120, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id = ?", id));
    assertEquals(LocalDate.of(2010, 1, 31), date(id, "next_billing_date"));
    assertEquals(120, service.billSubscription(id, TODAY).size());
    assertEquals(49, service.billSubscription(id, TODAY).size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertTrue(service.billSubscription(id, TODAY).isEmpty());
    var firstPage = service.invoices(id, 200, 0);
    var secondPage = service.invoices(id, 200, 200);
    assertEquals(200, firstPage.size());
    assertEquals(89, secondPage.size());
    var allIds = new ArrayList<String>();
    firstPage.forEach(invoice -> allIds.add(invoice.id));
    secondPage.forEach(invoice -> allIds.add(invoice.id));
    assertEquals(289, allIds.stream().distinct().count());
    assertEquals(LocalDate.of(2024, 1, 31), secondPage.getLast().periodStart);
    assertTrue(service.invoices(id, 200, 400).isEmpty());
    service.changePlan(id, changeKey, new ChangePlan("pro"));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM invoices WHERE subscription_id = ? AND invoice_type='ADJUSTMENT'",
            id));
  }

  private void today(LocalDate date) {
    Instant instant = date.atTime(12, 0).atZone(ZONE).toInstant();
    when(clock.getZone()).thenReturn(ZONE);
    when(clock.instant()).thenReturn(instant);
  }

  private static Plan plan(String id, String price, String setupFee) {
    return new Plan(
        id,
        id + " plan",
        id + "-v1",
        "CNY",
        new BigDecimal(price),
        new BigDecimal(setupFee),
        "MONTHLY",
        true);
  }

  private String create(LocalDate start) {
    return service
        .create(key(), new CreateSubscription("customer-1", "basic", start))
        .subscription()
        .id;
  }

  private String active(LocalDate start) {
    String id = create(start);
    service.activate(id);
    return id;
  }

  private List<Invoice> periodic(String subscriptionId) {
    return service.invoices(subscriptionId).stream()
        .filter(invoice -> "PERIODIC".equals(invoice.invoiceType))
        .sorted(Comparator.comparing(invoice -> invoice.periodStart))
        .toList();
  }

  private List<Invoice> adjustments(String subscriptionId) {
    return service.invoices(subscriptionId).stream()
        .filter(invoice -> "ADJUSTMENT".equals(invoice.invoiceType))
        .toList();
  }

  private int count(String sql, String value) {
    return jdbc.queryForObject(sql, Integer.class, value);
  }

  private LocalDate date(String subscriptionId, String column) {
    // Column names are fixed literals from this test, never user input.
    return jdbc.queryForObject(
        "SELECT " + column + " FROM subscriptions WHERE id = ?", LocalDate.class, subscriptionId);
  }

  private Map<String, Object> invoiceRow(String id) {
    return jdbc.queryForMap("SELECT * FROM invoices WHERE id = ?", id);
  }

  private List<Map<String, Object>> itemRows(String id) {
    return jdbc.queryForList("SELECT * FROM invoice_items WHERE invoice_id = ? ORDER BY id", id);
  }

  private static String key() {
    return "it-" + UUID.randomUUID();
  }

  private void awaitSubscriptionLockWait(String subscriptionId) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      boolean waiting =
          jdbc.queryForList("SHOW FULL PROCESSLIST").stream()
              .anyMatch(
                  row -> {
                    String sql = String.valueOf(row.get("Info"));
                    return sql.contains("subscriptions")
                        && sql.contains(subscriptionId)
                        && sql.contains("FOR UPDATE");
                  });
      if (waiting) return;
      Thread.sleep(20);
    }
    fail("The void request never reached its database subscription lock; race was not exercised");
  }

  private static <T> List<T> concurrently(int threads, Callable<T> operation) throws Exception {
    var ready = new CountDownLatch(threads);
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(threads)) {
      var futures = new ArrayList<java.util.concurrent.Future<T>>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, TimeUnit.SECONDS), "Concurrent workers did not start");
                  return operation.call();
                }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS), "Concurrent workers were not ready");
      start.countDown();
      var results = new ArrayList<T>();
      for (var future : futures) {
        results.add(future.get(40, TimeUnit.SECONDS));
      }
      return results;
    }
  }
}
