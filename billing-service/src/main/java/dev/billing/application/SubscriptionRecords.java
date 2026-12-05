package dev.billing.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import dev.billing.application.Models.SubscriptionView;
import dev.billing.domain.Money;
import dev.billing.infrastructure.persistence.EventMapper;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import dev.billing.infrastructure.persistence.Rows.SubscriptionEvent;
import dev.billing.infrastructure.persistence.SnapshotMapper;
import dev.billing.infrastructure.persistence.SubscriptionMapper;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The subscription row, its append-only price revisions, and its audit history. */
@Component
class SubscriptionRecords {
  private final SubscriptionMapper subscriptions;
  private final SnapshotMapper snapshots;
  private final EventMapper events;
  private final BillingTime time;

  SubscriptionRecords(
      SubscriptionMapper subscriptions,
      SnapshotMapper snapshots,
      EventMapper events,
      BillingTime time) {
    this.subscriptions = subscriptions;
    this.snapshots = snapshots;
    this.events = events;
    this.time = time;
  }

  Subscription lock(String id) {
    Subscription subscription = subscriptions.lock(id);
    if (subscription == null) throw BillingException.missing("Subscription");
    return subscription;
  }

  @Transactional(readOnly = true)
  Subscription find(String id) {
    Subscription subscription = subscriptions.selectById(id);
    if (subscription == null) throw BillingException.missing("Subscription");
    return subscription;
  }

  SubscriptionView detail(String id) {
    Subscription subscription = find(id);
    return BillingViews.subscriptionView(
        subscription,
        currentSnapshot(subscription),
        events.selectList(
            new QueryWrapper<SubscriptionEvent>()
                .eq("subscription_id", id)
                .orderByAsc("created_at", "id")));
  }

  PriceSnapshot currentSnapshot(Subscription subscription) {
    PriceSnapshot snapshot = snapshots.selectById(subscription.currentSnapshotId);
    if (snapshot == null || !subscription.id.equals(snapshot.subscriptionId)) {
      throw BillingException.inconsistent("Subscription has no matching current price snapshot");
    }
    return snapshot;
  }

  PriceSnapshot appendSnapshot(
      Subscription subscription, Plan plan, LocalDate effective, int revision) {
    PriceSnapshot snapshot = new PriceSnapshot();
    snapshot.id = UUID.randomUUID().toString();
    snapshot.subscriptionId = subscription.id;
    snapshot.planId = plan.id();
    snapshot.planName = plan.name();
    snapshot.planVersion = plan.version();
    snapshot.currency = plan.currency();
    snapshot.billingPeriod = plan.billingPeriod();
    snapshot.price = Money.price(plan.price());
    snapshot.setupFee = Money.price(plan.setupFee());
    snapshot.effectiveDate = effective;
    snapshot.revision = revision;
    snapshot.createdAt = time.utcNow();
    snapshots.insert(snapshot);
    return snapshot;
  }

  void save(Subscription subscription) {
    subscription.updatedAt = time.utcNow();
    subscriptions.updateById(subscription);
  }

  void recordEvent(
      Subscription subscription,
      String type,
      LocalDate effective,
      String oldSnapshot,
      String newSnapshot,
      String detail) {
    SubscriptionEvent event = new SubscriptionEvent();
    event.id = UUID.randomUUID().toString();
    event.subscriptionId = subscription.id;
    event.eventType = type;
    event.effectiveDate = effective;
    event.oldSnapshotId = oldSnapshot;
    event.newSnapshotId = newSnapshot;
    event.detail = detail;
    event.createdAt = time.utcNow();
    events.insert(event);
  }
}
