package dev.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.billing.application.BillingApplicationService;
import dev.billing.application.BillingException;
import dev.billing.application.InvoiceApplicationService;
import dev.billing.application.Models.AdjustInvoice;
import dev.billing.application.Models.ChangePlan;
import dev.billing.application.Models.CreateSubscription;
import dev.billing.application.Models.InvoiceSummary;
import dev.billing.application.PlanChangeApplicationService;
import dev.billing.application.SubscriptionApplicationService;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Customer;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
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
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
  // The original create-subscription command's SHA-256 for legacy-customer / basic / 2024-02-15.
  private static final String LEGACY_HASH =
      "591f22931c7ffbfff3f7cffd14870d11f06131b1d232990d6820bd05619aaa37";

  @Container
  static final MySQLContainer<?> MYSQL =
      new MySQLContainer<>("mysql:8.0.42").withDatabaseName("billing");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
    properties.add("spring.datasource.username", MYSQL::getUsername);
    properties.add("spring.datasource.password", MYSQL::getPassword);
  }

  @Autowired BillingApplicationService billing;
  @Autowired SubscriptionApplicationService subscriptions;
  @Autowired PlanChangeApplicationService planChanges;
  @Autowired InvoiceApplicationService invoiceService;
  @Autowired JdbcTemplate jdbc;
  @Autowired DataSource dataSource;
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
    var created = subscriptions.create(key, request);
    String id = created.subscription().id();

    assertEquals("PENDING", created.subscription().status());
    assertEquals(new BigDecimal("99.00"), created.snapshot().price());
    assertEquals("basic-v1", created.snapshot().planVersion());
    assertEquals(id, subscriptions.create(key, request).subscription().id());
    assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE id = ?", id));
    assertEquals(1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
    assertEquals(
        1, count("SELECT COUNT(*) FROM subscription_events WHERE subscription_id = ?", id));
    assertTrue(billing.billSubscription(id, TODAY).isEmpty());
    assertTrue(invoiceService.invoices(id).isEmpty());

    var conflict =
        assertThrows(
            BillingException.class,
            () ->
                subscriptions.create(
                    key, new CreateSubscription("customer-1", "pro", LocalDate.of(2024, 1, 31))));
    assertEquals(409, conflict.status());
  }

  @Test
  void concurrentSameRequestCommitsOneSubscriptionAndOneSnapshot() throws Exception {
    String key = key();
    var request = new CreateSubscription("customer-1", "basic", LocalDate.of(2024, 1, 31));

    List<String> ids =
        concurrently(6, () -> subscriptions.create(key, request).subscription().id());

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
  void createAndPlanChangeReadEveryReferenceOutsideTheDatabaseTransaction() {
    String customerId = key();
    when(references.customer(customerId))
        .thenAnswer(
            call -> {
              assertNoDatabaseTransaction();
              return new Customer(customerId, "Test Customer", "c@example.test", true);
            });
    when(references.plan("basic"))
        .thenAnswer(
            call -> {
              assertNoDatabaseTransaction();
              return plan("basic", "99.00", "10.00");
            });
    when(references.plan("pro"))
        .thenAnswer(
            call -> {
              assertNoDatabaseTransaction();
              return plan("pro", "199.00", "0.00");
            });

    var created = subscriptions.create(key(), new CreateSubscription(customerId, "basic", TODAY));
    String id = created.subscription().id();
    subscriptions.activate(id);
    var changed = planChanges.changePlan(id, key(), new ChangePlan("pro"));
    assertEquals("basic-v1", created.snapshot().planVersion());
    assertEquals("pro-v1", changed.subscription().snapshot().planVersion());
    assertEquals(new BigDecimal("199.00"), changed.subscription().snapshot().price());
  }

  @Test
  void persistedLegacyFingerprintReplaysWhileCustomerAndCatalogAreDown() {
    String key = key();
    var request = new CreateSubscription("legacy-customer", "basic", TODAY);
    var existing = subscriptions.create(key(), request);
    jdbc.update(
        "INSERT INTO idempotency_records(idempotency_key, request_hash, resource_id, created_at)"
            + " VALUES(?, ?, ?, UTC_TIMESTAMP(6))",
        key,
        LEGACY_HASH,
        existing.subscription().id());
    var outage = new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Down");
    doThrow(outage).when(references).customer(anyString());
    doThrow(outage).when(references).plan(anyString());
    clearInvocations(references);

    assertEquals(existing, subscriptions.create(key, request));
    var conflict =
        assertThrows(
            BillingException.class,
            () ->
                subscriptions.create(key, new CreateSubscription("legacy-customer", "pro", TODAY)));
    assertEquals(409, conflict.status());
    verifyNoInteractions(references);
  }

  @Test
  void committedIncompleteIdempotencyRecordIsReportedWithoutRemoteReadsOrNewWrites() {
    String key = key();
    var request = new CreateSubscription("legacy-customer", "basic", TODAY);
    jdbc.update(
        "INSERT INTO idempotency_records(idempotency_key, request_hash, created_at)"
            + " VALUES(?, ?, UTC_TIMESTAMP(6))",
        key,
        LEGACY_HASH);
    int before = count("SELECT COUNT(*) FROM subscriptions WHERE customer_id=?", "legacy-customer");
    clearInvocations(references);

    var error = assertThrows(BillingException.class, () -> subscriptions.create(key, request));
    assertEquals(500, error.status());
    assertEquals("DATA_INCONSISTENCY", error.code());
    assertEquals(
        before, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id=?", "legacy-customer"));
    verifyNoInteractions(references);
  }

  @Test
  void catalogFailurePreservesMissingAndIneligibleSubscriptionErrors() {
    String pending = create(TODAY);
    String active = active(TODAY);
    doThrow(new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Catalog is unavailable"))
        .when(references)
        .plan("pro");
    ChangePlan change = new ChangePlan("pro");
    var missing =
        assertThrows(BillingException.class, () -> planChanges.changePlan(key(), key(), change));
    var ineligible =
        assertThrows(BillingException.class, () -> planChanges.changePlan(pending, key(), change));
    var unavailable =
        assertThrows(BillingException.class, () -> planChanges.changePlan(active, key(), change));
    assertEquals(404, missing.status());
    assertEquals("NOT_FOUND", missing.code());
    assertEquals(409, ineligible.status());
    assertEquals("STATE_CONFLICT", ineligible.code());
    assertEquals(503, unavailable.status());
    assertEquals("DEPENDENCY_UNAVAILABLE", unavailable.code());
    assertTrue(periodic(active).isEmpty());
  }

  @Test
  void finalClaimRejectsACompetingPayloadThatCommitsWhileCatalogIsStillReading() throws Exception {
    String key = key();
    String customerId = key();
    var slowRequest = new CreateSubscription(customerId, "slow", TODAY);
    var fastRequest = new CreateSubscription(customerId, "basic", TODAY);
    var enteredCatalog = new CountDownLatch(1);
    var releaseCatalog = new CountDownLatch(1);
    when(references.plan("slow"))
        .thenAnswer(
            call -> {
              assertNoDatabaseTransaction();
              enteredCatalog.countDown();
              assertTrue(releaseCatalog.await(20, TimeUnit.SECONDS));
              return plan("slow", "49.00", "0.00");
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var slow =
          executor.submit(
              () ->
                  assertThrows(
                      BillingException.class, () -> subscriptions.create(key, slowRequest)));
      try {
        assertTrue(enteredCatalog.await(10, TimeUnit.SECONDS));
        var winner =
            executor.submit(() -> subscriptions.create(key, fastRequest)).get(10, TimeUnit.SECONDS);
        assertEquals("basic", winner.snapshot().planId());
        assertEquals(
            winner.subscription().id(),
            jdbc.queryForObject(
                "SELECT resource_id FROM idempotency_records WHERE idempotency_key=?",
                String.class,
                key));
      } finally {
        releaseCatalog.countDown();
      }
      assertEquals(409, slow.get(10, TimeUnit.SECONDS).status());
      assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id=?", customerId));
    }
  }

  @Test
  void lookupFailureReplaysTheIdenticalRequestCommittedDuringThatLookup() throws Exception {
    String key = key();
    String customerId = key();
    var request = new CreateSubscription(customerId, "basic", TODAY);
    var reads = new AtomicInteger();
    var waitingForCatalog = new CountDownLatch(1);
    var winnerFinished = new CountDownLatch(1);
    when(references.plan("basic"))
        .thenAnswer(
            call -> {
              if (reads.getAndIncrement() == 0) {
                waitingForCatalog.countDown();
                assertTrue(winnerFinished.await(20, TimeUnit.SECONDS));
                throw new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Read timed out");
              }
              return plan("basic", "99.00", "10.00");
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var slow = executor.submit(() -> subscriptions.create(key, request));
      String committedId;
      try {
        assertTrue(waitingForCatalog.await(10, TimeUnit.SECONDS));
        committedId =
            executor
                .submit(() -> subscriptions.create(key, request))
                .get(10, TimeUnit.SECONDS)
                .subscription()
                .id();
      } finally {
        winnerFinished.countDown();
      }
      assertEquals(committedId, slow.get(10, TimeUnit.SECONDS).subscription().id());
      assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id=?", customerId));
      assertEquals(2, reads.get());
    }
  }

  @Test
  void simultaneousIdenticalPlanChangesReturnOneAdjustmentAndReplayDuringCatalogOutage()
      throws Exception {
    String id = active(TODAY);
    String changeKey = key();
    var command = new ChangePlan("pro");
    var bothReading = new CountDownLatch(2);
    when(references.plan("pro"))
        .thenAnswer(
            call -> {
              assertNoDatabaseTransaction();
              bothReading.countDown();
              assertTrue(
                  bothReading.await(10, TimeUnit.SECONDS), "Both requests must miss the fast path");
              return plan("pro", "199.00", "0.00");
            });
    var ids =
        concurrently(
            2, () -> planChanges.changePlan(id, changeKey, command).adjustment().invoice().id());
    assertEquals(ids.getFirst(), ids.getLast());
    assertEquals(1, adjustments(id).size());
    assertEquals(2, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id=?", id));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM subscription_events WHERE subscription_id=? AND"
                + " event_type='PLAN_CHANGED'",
            id));
    doThrow(new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Down"))
        .when(references)
        .plan(anyString());
    clearInvocations(references);
    assertEquals(
        ids.getFirst(), planChanges.changePlan(id, changeKey, command).adjustment().invoice().id());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> planChanges.changePlan(id, changeKey, new ChangePlan("lite")))
            .status());
    verifyNoInteractions(references);
  }

  @Test
  void activationAndHistoricalMonthEndBillingChargeSetupOnlyOnce() {
    String id = create(LocalDate.of(2023, 12, 31));
    subscriptions.activate(id);
    subscriptions.activate(id);
    List<String> generated = billing.billSubscription(id, TODAY);
    List<InvoiceSummary> invoices = periodic(id);

    assertEquals(2, generated.size());
    assertEquals(2, invoices.size());
    assertEquals(LocalDate.of(2023, 12, 31), invoices.get(0).periodStart());
    assertEquals(LocalDate.of(2024, 1, 31), invoices.get(0).periodEnd());
    assertEquals(LocalDate.of(2024, 1, 31), invoices.get(1).periodStart());
    assertEquals(LocalDate.of(2024, 2, 29), invoices.get(1).periodEnd());
    assertEquals(new BigDecimal("109.00"), invoices.get(0).total());
    assertEquals(new BigDecimal("99.00"), invoices.get(1).total());
    assertEquals(2, invoiceService.invoice(invoices.get(0).id()).items().size());
    assertEquals(1, invoiceService.invoice(invoices.get(1).id()).items().size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertEquals(2, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id = ?", id));
    assertTrue(billing.billSubscription(id, TODAY).isEmpty());
    assertEquals(2, periodic(id).size());
  }

  @Test
  void concurrentBillingCreatesOneInvoicePerPeriodAndAdvancesOnce() throws Exception {
    String id = create(LocalDate.of(2023, 12, 31));
    subscriptions.activate(id);

    List<List<String>> results = concurrently(6, () -> billing.billSubscription(id, TODAY));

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
    subscriptions.activate(id);
    billing.billSubscription(id, TODAY);

    var invoice = periodic(id).getFirst();
    assertEquals(new BigDecimal("109.00"), invoice.total());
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
    billing.billSubscription(id, TODAY);
    InvoiceSummary original = periodic(id).getFirst();
    invoiceService.confirmInvoice(original.id());
    Map<String, Object> originalRow = invoiceRow(original.id());
    List<Map<String, Object>> originalItems = itemRows(original.id());

    String upgradeKey = key();
    planChanges.changePlan(id, upgradeKey, new ChangePlan("pro"));
    planChanges.changePlan(id, upgradeKey, new ChangePlan("pro"));
    List<InvoiceSummary> firstChanges = adjustments(id);
    assertEquals(1, firstChanges.size());
    assertEquals(new BigDecimal("48.28"), firstChanges.getFirst().total());
    assertEquals(original.id(), firstChanges.getFirst().originalInvoiceId());
    invoiceService.confirmInvoice(firstChanges.getFirst().id());

    planChanges.changePlan(id, key(), new ChangePlan("lite"));
    List<InvoiceSummary> changes = adjustments(id);
    assertEquals(2, changes.size());
    assertTrue(
        changes.stream().anyMatch(invoice -> new BigDecimal("-72.42").equals(invoice.total())));
    assertEquals(3, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM invoice_adjustments WHERE original_invoice_id = ?",
            original.id()));
    assertEquals(originalRow, invoiceRow(original.id()));
    assertEquals(originalItems, itemRows(original.id()));

    today(LocalDate.of(2024, 3, 1));
    billing.billSubscription(id, LocalDate.of(2024, 3, 1));
    InvoiceSummary next = periodic(id).getLast();
    assertEquals(LocalDate.of(2024, 2, 29), next.periodStart());
    assertEquals(LocalDate.of(2024, 3, 31), next.periodEnd());
    assertEquals(new BigDecimal("49.00"), next.total());
    assertEquals(1, invoiceService.invoice(next.id()).items().size());
  }

  @Test
  void sameDayPlanRoundTripHasExactlyZeroNetProrationAfterCumulativeRounding() {
    String id = active(LocalDate.of(2024, 1, 31));
    when(references.plan("enterprise")).thenReturn(plan("enterprise", "299.00", "0.00"));

    planChanges.changePlan(id, key(), new ChangePlan("enterprise"));
    planChanges.changePlan(id, key(), new ChangePlan("pro"));
    planChanges.changePlan(id, key(), new ChangePlan("basic"));

    var charges = adjustments(id);
    assertEquals(3, charges.size());
    assertEquals(
        new BigDecimal("0.00"),
        charges.stream()
            .map(invoice -> invoice.total())
            .reduce(new BigDecimal("0.00"), BigDecimal::add));
    assertTrue(
        charges.stream().anyMatch(invoice -> new BigDecimal("96.55").equals(invoice.total())));
    assertTrue(
        charges.stream().anyMatch(invoice -> new BigDecimal("-48.27").equals(invoice.total())));
    assertTrue(
        charges.stream().anyMatch(invoice -> new BigDecimal("-48.28").equals(invoice.total())));
    assertEquals("basic", subscriptions.subscription(id).snapshot().planId());
  }

  @Test
  void crossingMidnightDuringPlanChangeKeepsOneBusinessDateForTheWholeOperation() {
    String id = active(LocalDate.of(2024, 1, 31));
    Instant before = LocalDate.of(2024, 2, 28).atTime(23, 59, 59).atZone(ZONE).toInstant();
    Instant after = before.plusSeconds(2);
    when(clock.instant()).thenReturn(before, after);

    var changed = planChanges.changePlan(id, key(), new ChangePlan("pro"));

    assertEquals(LocalDate.of(2024, 2, 28), changed.subscription().snapshot().effectiveDate());
    assertEquals(LocalDate.of(2024, 2, 28), changed.adjustment().invoice().periodStart());
    assertEquals(LocalDate.of(2024, 2, 29), changed.adjustment().invoice().periodEnd());
    assertEquals(new BigDecimal("3.45"), changed.adjustment().invoice().total());
    assertEquals(1, periodic(id).size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertTrue(
        changed.subscription().events().stream()
            .filter(event -> "PLAN_CHANGED".equals(event.eventType()))
            .allMatch(event -> LocalDate.of(2024, 2, 28).equals(event.effectiveDate())));
  }

  @Test
  void adjustmentCannotBeConfirmedBeforeOriginalAndPreventsVoidingItsDraftOriginal() {
    String id = active(LocalDate.of(2024, 1, 31));
    planChanges.changePlan(id, key(), new ChangePlan("pro"));
    InvoiceSummary original = periodic(id).getFirst();
    InvoiceSummary adjustment = adjustments(id).getFirst();

    assertEquals("DRAFT", original.status());
    assertEquals(
        409,
        assertThrows(BillingException.class, () -> invoiceService.confirmInvoice(adjustment.id()))
            .status());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () ->
                    invoiceService.voidInvoice(original.id(), "Cannot leave an orphan adjustment"))
            .status());
    invoiceService.confirmInvoice(original.id());
    invoiceService.confirmInvoice(adjustment.id());
    assertEquals("CONFIRMED", invoiceService.invoice(adjustment.id()).invoice().status());
  }

  @Test
  void concurrentPlanChangeAndVoidObserveAdjustmentCommittedWhileVoidWaitedForSubscriptionLock()
      throws Exception {
    String id = active(LocalDate.of(2024, 1, 31));
    billing.billSubscription(id, TODAY);
    InvoiceSummary original = periodic(id).getFirst();
    // Hold the original invoice in MySQL. The change acquires its subscription first,
    // then waits on our invoice lock. Voiding must now wait for the change's subscription.
    try (var executor = Executors.newFixedThreadPool(2);
        var blocker = dataSource.getConnection()) {
      lockRow(blocker, "SELECT id FROM invoices WHERE id = ? FOR UPDATE", original.id());
      var change = executor.submit(() -> planChanges.changePlan(id, key(), new ChangePlan("pro")));
      awaitLockQueries("invoices", id, 1);
      var voidAttempt =
          executor.submit(
              () ->
                  assertThrows(
                      BillingException.class,
                      () -> invoiceService.voidInvoice(original.id(), "Race with plan change")));
      awaitLockQueries("subscriptions", id, 1);
      blocker.rollback();
      change.get(20, TimeUnit.SECONDS);
      assertEquals(409, voidAttempt.get(20, TimeUnit.SECONDS).status());
    }

    assertEquals("DRAFT", invoiceService.invoice(original.id()).invoice().status());
    assertEquals(1, adjustments(id).size());
    invoiceService.confirmInvoice(original.id());
    invoiceService.confirmInvoice(adjustments(id).getFirst().id());
  }

  @Test
  void periodicBillingAndPlanChangeSerializeOnTheSubscription() throws Exception {
    String id = active(LocalDate.of(2024, 1, 31));
    contendForSubscription(
        id,
        () -> billing.billSubscription(id, TODAY),
        () -> planChanges.changePlan(id, key(), new ChangePlan("pro")));

    assertEquals(1, periodic(id).size());
    assertEquals(1, adjustments(id).size());
    var original = periodic(id).getFirst();
    var change = adjustments(id).getFirst();
    assertEquals(new BigDecimal("109.00"), original.total());
    assertEquals(original.id(), change.originalInvoiceId());
    assertEquals(new BigDecimal("48.28"), change.total());
    assertEquals("pro-v1", subscriptions.subscription(id).snapshot().planVersion());
    assertEquals(1, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id=?", id));
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
  }

  @Test
  void periodicBillingAndCancellationSerializeWithoutAnExtraCharge() throws Exception {
    String id = active(LocalDate.of(2024, 1, 31));
    contendForSubscription(
        id, () -> billing.billSubscription(id, TODAY), () -> subscriptions.cancel(id));

    assertEquals(1, periodic(id).size());
    assertEquals(new BigDecimal("109.00"), periodic(id).getFirst().total());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "cancel_effective_date"));
    today(LocalDate.of(2024, 2, 29));
    assertTrue(billing.billSubscription(id, LocalDate.of(2024, 2, 29)).isEmpty());
    assertEquals("CANCELLED", subscriptions.subscription(id).subscription().status());
    assertEquals(1, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id=?", id));
  }

  @Test
  void planChangeAndConfirmationPreserveTheOriginalCharges() throws Exception {
    String id = active(LocalDate.of(2024, 1, 31));
    String originalId = billing.billSubscription(id, TODAY).getFirst();
    var originalItems = itemRows(originalId);
    contendForSubscription(
        id,
        () -> planChanges.changePlan(id, key(), new ChangePlan("pro")),
        () -> invoiceService.confirmInvoice(originalId));

    assertEquals(1, periodic(id).size());
    var original = invoiceService.invoice(originalId).invoice();
    assertEquals("CONFIRMED", original.status());
    assertEquals(new BigDecimal("109.00"), original.total());
    assertEquals(originalItems, itemRows(originalId));
    assertEquals(1, adjustments(id).size());
    var change = adjustments(id).getFirst();
    assertEquals(originalId, change.originalInvoiceId());
    assertEquals("DRAFT", change.status());
    assertEquals(new BigDecimal("48.28"), change.total());
  }

  @Test
  void competingConfirmationsBothReturnTheCommittedInvoice() throws Exception {
    String id = active(TODAY);
    String originalId = billing.billSubscription(id, TODAY).getFirst();
    var statuses = new java.util.concurrent.ConcurrentLinkedQueue<String>();
    Callable<Boolean> confirm =
        () -> statuses.add(invoiceService.confirmInvoice(originalId).invoice().status());
    contendForSubscription(id, confirm, confirm);
    assertEquals(List.of("CONFIRMED", "CONFIRMED"), List.copyOf(statuses));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM subscription_events WHERE subscription_id=? AND"
                + " event_type='INVOICE_CONFIRMED'",
            id));
  }

  @Test
  void confirmedInvoiceStaysUnchangedAndManualCreditIsSeparateAndIdempotent() {
    String id = active(LocalDate.of(2024, 1, 31));
    billing.billSubscription(id, TODAY);
    InvoiceSummary original = periodic(id).getFirst();
    String adjustmentKey = key();
    var correction = new AdjustInvoice(new BigDecimal("-5.00"), "Correct setup fee");

    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> invoiceService.adjustInvoice(original.id(), adjustmentKey, correction))
            .status());
    assertEquals(
        0,
        count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", adjustmentKey));
    invoiceService.confirmInvoice(original.id());
    Map<String, Object> originalRow = invoiceRow(original.id());
    List<Map<String, Object>> originalItems = itemRows(original.id());
    invoiceService.confirmInvoice(original.id());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> invoiceService.voidInvoice(original.id(), "Late correction"))
            .status());

    invoiceService.adjustInvoice(original.id(), adjustmentKey, correction);
    invoiceService.adjustInvoice(original.id(), adjustmentKey, correction);
    assertEquals(1, adjustments(id).size());
    InvoiceSummary credit = adjustments(id).getFirst();
    assertEquals(new BigDecimal("-5.00"), credit.total());
    assertEquals(original.id(), credit.originalInvoiceId());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () ->
                    invoiceService.adjustInvoice(
                        original.id(),
                        adjustmentKey,
                        new AdjustInvoice(new BigDecimal("-6.00"), "Different correction")))
            .status());
    invoiceService.confirmInvoice(credit.id());
    assertEquals(originalRow, invoiceRow(original.id()));
    assertEquals(originalItems, itemRows(original.id()));
  }

  @Test
  void voidedDraftIsNotReissuedForSamePeriodAndCannotBeConfirmed() {
    String id = active(LocalDate.of(2024, 1, 31));
    billing.billSubscription(id, TODAY);
    InvoiceSummary original = periodic(id).getFirst();

    invoiceService.voidInvoice(original.id(), "Draft rejected");
    invoiceService.voidInvoice(original.id(), "Draft rejected");
    assertEquals("VOID", invoiceService.invoice(original.id()).invoice().status());
    assertEquals(
        409,
        assertThrows(BillingException.class, () -> invoiceService.confirmInvoice(original.id()))
            .status());
    assertTrue(billing.billSubscription(id, TODAY).isEmpty());
    assertEquals(1, periodic(id).size());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> planChanges.changePlan(id, key(), new ChangePlan("pro")))
            .status());
  }

  @Test
  void maximumLengthVoidReasonIsAcceptedAndPreservedWithAuditEvent() {
    String id = active(LocalDate.of(2024, 1, 31));
    billing.billSubscription(id, TODAY);
    InvoiceSummary original = periodic(id).getFirst();
    String reason = "原因".repeat(250);

    var result = invoiceService.voidInvoice(original.id(), reason);

    assertEquals("VOID", result.invoice().status());
    assertEquals(reason, result.invoice().voidReason());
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
    subscriptions.cancel(id);
    subscriptions.cancel(id);

    assertEquals(LocalDate.of(2024, 2, 29), date(id, "cancel_effective_date"));
    assertEquals(1, periodic(id).size());
    assertEquals(new BigDecimal("109.00"), periodic(id).getFirst().total());
    assertTrue(adjustments(id).isEmpty());
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> planChanges.changePlan(id, key(), new ChangePlan("pro")))
            .status());

    today(LocalDate.of(2024, 3, 31));
    assertTrue(billing.billSubscription(id, LocalDate.of(2024, 3, 31)).isEmpty());
    assertEquals(1, periodic(id).size());
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, id));
  }

  @Test
  void pendingAndFutureActiveSubscriptionsCancelWithoutCharging() {
    String pending = create(LocalDate.of(2024, 1, 31));
    subscriptions.cancel(pending);
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject(
            "SELECT status FROM subscriptions WHERE id = ?", String.class, pending));
    assertTrue(invoiceService.invoices(pending).isEmpty());
    assertEquals(
        409, assertThrows(BillingException.class, () -> subscriptions.activate(pending)).status());

    String future = active(LocalDate.of(2024, 3, 31));
    subscriptions.cancel(future);
    assertEquals(
        "CANCELLED",
        jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, future));
    today(LocalDate.of(2024, 4, 1));
    assertTrue(billing.billSubscription(future, LocalDate.of(2024, 4, 1)).isEmpty());
    assertTrue(invoiceService.invoices(future).isEmpty());
  }

  @Test
  void cancellingOnStartDayHasSameChargeAndBoundaryBeforeOrAfterScheduledBilling() {
    String cancelledBeforeScheduler = active(TODAY);
    String cancelledAfterScheduler = active(TODAY);

    subscriptions.cancel(cancelledBeforeScheduler);
    billing.billSubscription(cancelledAfterScheduler, TODAY);
    subscriptions.cancel(cancelledAfterScheduler);

    for (String id : List.of(cancelledBeforeScheduler, cancelledAfterScheduler)) {
      assertEquals(LocalDate.of(2024, 3, 15), date(id, "cancel_effective_date"));
      assertEquals(1, periodic(id).size());
      assertEquals(new BigDecimal("109.00"), periodic(id).getFirst().total());
      assertEquals(
          "ACTIVE",
          jdbc.queryForObject("SELECT status FROM subscriptions WHERE id = ?", String.class, id));
      assertTrue(billing.billSubscription(id, TODAY).isEmpty());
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
        503,
        assertThrows(BillingException.class, () -> subscriptions.create(key, request)).status());
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", key));
    assertEquals(
        0, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id = ?", "outage-customer"));
    String id = subscriptions.create(key, request).subscription().id();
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

    assertThrows(RuntimeException.class, () -> subscriptions.create(key, request));
    assertEquals(0, count("SELECT COUNT(*) FROM subscriptions WHERE customer_id = ?", customerId));
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", key));

    when(references.plan(planId)).thenReturn(plan(planId, "99.00", "0.00"));
    String id = subscriptions.create(key, request).subscription().id();
    assertEquals(1, count("SELECT COUNT(*) FROM subscriptions WHERE id = ?", id));
    assertEquals(1, count("SELECT COUNT(*) FROM price_snapshots WHERE subscription_id = ?", id));
  }

  @Test
  void billingRunCannotGenerateFutureInvoices() {
    String id = active(TODAY);

    assertThrows(BillingException.class, () -> billing.billSubscription(id, TODAY.plusDays(1)));
    assertTrue(invoiceService.invoices(id).isEmpty());
  }

  @Test
  void catchUpIsBoundedAndCannotChangePriceUntilHistoricalPeriodsAreCompleted() {
    String id = active(LocalDate.of(2000, 1, 31));
    String changeKey = key();
    assertEquals(
        409,
        assertThrows(
                BillingException.class,
                () -> planChanges.changePlan(id, changeKey, new ChangePlan("pro")))
            .status());
    assertEquals(0, count("SELECT COUNT(*) FROM invoices WHERE subscription_id = ?", id));
    assertEquals(
        0, count("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?", changeKey));

    assertEquals(120, billing.billSubscription(id, TODAY).size());
    assertEquals(
        120, count("SELECT COUNT(*) FROM billing_executions WHERE subscription_id = ?", id));
    assertEquals(LocalDate.of(2010, 1, 31), date(id, "next_billing_date"));
    assertEquals(120, billing.billSubscription(id, TODAY).size());
    assertEquals(49, billing.billSubscription(id, TODAY).size());
    assertEquals(LocalDate.of(2024, 2, 29), date(id, "next_billing_date"));
    assertTrue(billing.billSubscription(id, TODAY).isEmpty());
    var firstPage = invoiceService.invoices(id, 200, 0);
    var secondPage = invoiceService.invoices(id, 200, 200);
    assertEquals(200, firstPage.size());
    assertEquals(89, secondPage.size());
    var allIds = new ArrayList<String>();
    firstPage.forEach(invoice -> allIds.add(invoice.id()));
    secondPage.forEach(invoice -> allIds.add(invoice.id()));
    assertEquals(289, allIds.stream().distinct().count());
    assertEquals(LocalDate.of(2024, 1, 31), secondPage.getLast().periodStart());
    assertTrue(invoiceService.invoices(id, 200, 400).isEmpty());
    planChanges.changePlan(id, changeKey, new ChangePlan("pro"));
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
    return subscriptions
        .create(key(), new CreateSubscription("customer-1", "basic", start))
        .subscription()
        .id();
  }

  private String active(LocalDate start) {
    String id = create(start);
    subscriptions.activate(id);
    return id;
  }

  private List<InvoiceSummary> periodic(String subscriptionId) {
    return invoiceService.invoices(subscriptionId).stream()
        .filter(invoice -> "PERIODIC".equals(invoice.invoiceType()))
        .sorted(Comparator.comparing(invoice -> invoice.periodStart()))
        .toList();
  }

  private List<InvoiceSummary> adjustments(String subscriptionId) {
    return invoiceService.invoices(subscriptionId).stream()
        .filter(invoice -> "ADJUSTMENT".equals(invoice.invoiceType()))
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

  private void assertNoDatabaseTransaction() {
    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
    assertFalse(TransactionSynchronizationManager.hasResource(dataSource));
  }

  private void contendForSubscription(String id, Callable<?> first, Callable<?> second)
      throws Exception {
    try (var executor = Executors.newFixedThreadPool(2);
        var blocker = dataSource.getConnection()) {
      lockRow(blocker, "SELECT id FROM subscriptions WHERE id = ? FOR UPDATE", id);
      var firstWorker = executor.submit(first);
      var secondWorker = executor.submit(second);
      awaitLockQueries("subscriptions", id, 2);
      blocker.rollback();
      firstWorker.get(20, TimeUnit.SECONDS);
      secondWorker.get(20, TimeUnit.SECONDS);
    }
  }

  private static void lockRow(Connection connection, String sql, String id) throws SQLException {
    connection.setAutoCommit(false);
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, id);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
      }
    }
  }

  private void awaitLockQueries(String table, String recordId, int expectedWaiters)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      long waiters =
          jdbc.queryForList("SHOW FULL PROCESSLIST").stream()
              .map(row -> String.valueOf(row.get("Info")))
              .filter(
                  sql ->
                      sql.contains(table) && sql.contains(recordId) && sql.contains("FOR UPDATE"))
              .count();
      if (waiters >= expectedWaiters) return;
      Thread.sleep(20);
    }
    fail(
        "Did not observe "
            + expectedWaiters
            + " pending lock queries on "
            + table
            + " for "
            + recordId);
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
