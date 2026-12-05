package dev.billing.application;

import dev.billing.application.Models.CreateSubscription;
import dev.billing.application.Models.SubscriptionView;
import dev.billing.domain.BillingCalendar;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.SubscriptionMapper;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Customer;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SubscriptionApplicationService {
  private static final LocalDate EARLIEST_START = LocalDate.of(2000, 1, 1);
  private final SubscriptionMapper subscriptions;
  private final SubscriptionRecords records;
  private final BillingApplicationService billing;
  private final ReferenceGateway references;
  private final IdempotentReferenceWrite referenceWrites;
  private final BillingTime time;

  SubscriptionApplicationService(
      SubscriptionMapper subscriptions,
      SubscriptionRecords records,
      BillingApplicationService billing,
      ReferenceGateway references,
      IdempotentReferenceWrite referenceWrites,
      BillingTime time) {
    this.subscriptions = subscriptions;
    this.records = records;
    this.billing = billing;
    this.references = references;
    this.referenceWrites = referenceWrites;
    this.time = time;
  }

  public SubscriptionView create(String key, CreateSubscription command) {
    return referenceWrites.execute(
        key,
        "create-subscription",
        command,
        () -> fetchReferences(command),
        facts -> createPending(command.startDate(), facts),
        records::detail);
  }

  private CreationFacts fetchReferences(CreateSubscription command) {
    validateStartDate(command.startDate());
    return new CreationFacts(
        references.customer(command.customerId()), references.plan(command.planId()));
  }

  private String createPending(LocalDate startDate, CreationFacts facts) {
    validateStartDate(startDate);
    Subscription subscription = new Subscription();
    subscription.id = UUID.randomUUID().toString();
    subscription.customerId = facts.customer().id();
    subscription.customerName = facts.customer().name();
    subscription.customerEmail = facts.customer().email();
    subscription.status = "PENDING";
    subscription.anchorDate = startDate;
    subscription.nextBillingDate = startDate;
    subscription.nextPeriodIndex = 0;
    subscription.createdAt = time.utcNow();
    subscription.updatedAt = subscription.createdAt;
    subscriptions.insert(subscription);
    PriceSnapshot snapshot = records.appendSnapshot(subscription, facts.plan(), startDate, 1);
    subscription.currentSnapshotId = snapshot.id;
    subscriptions.updateById(subscription);
    records.recordEvent(
        subscription,
        "CREATED",
        startDate,
        null,
        snapshot.id,
        "Subscription created with authoritative catalog price");
    return subscription.id;
  }

  private void validateStartDate(LocalDate date) {
    if (date == null || date.isBefore(EARLIEST_START) || date.isAfter(time.today().plusYears(5))) {
      throw BillingException.invalid(
          "startDate must be between 2000-01-01 and five years from today");
    }
  }

  @Transactional(readOnly = true)
  public SubscriptionView subscription(String id) {
    return records.detail(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SubscriptionView activate(String id) {
    Subscription subscription = records.lock(id);
    if ("ACTIVE".equals(subscription.status)) return records.detail(id);
    if (!"PENDING".equals(subscription.status)) {
      throw BillingException.conflict("Only pending subscriptions may be activated");
    }
    subscription.status = "ACTIVE";
    records.save(subscription);
    records.recordEvent(
        subscription,
        "ACTIVATED",
        subscription.anchorDate,
        null,
        subscription.currentSnapshotId,
        "Subscription activated");
    return records.detail(id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SubscriptionView cancel(String id) {
    Subscription subscription = records.lock(id);
    if ("CANCELLED".equals(subscription.status) || subscription.cancelEffectiveDate != null) {
      return records.detail(id);
    }
    LocalDate businessDate = time.today();
    if ("PENDING".equals(subscription.status) || businessDate.isBefore(subscription.anchorDate)) {
      subscription.status = "CANCELLED";
      subscription.cancelEffectiveDate = businessDate;
      records.save(subscription);
      records.recordEvent(
          subscription, "CANCELLED", businessDate, null, null, "Cancelled before charging");
    } else {
      billing.catchUpForLockedSubscription(subscription, businessDate);
      subscription.cancelEffectiveDate =
          BillingCalendar.periodContaining(subscription.anchorDate, businessDate).end();
      records.save(subscription);
      records.recordEvent(
          subscription,
          "CANCELLATION_SCHEDULED",
          subscription.cancelEffectiveDate,
          null,
          null,
          "Cancellation at current period end; no refund");
    }
    return records.detail(id);
  }

  private record CreationFacts(Customer customer, Plan plan) {}
}
