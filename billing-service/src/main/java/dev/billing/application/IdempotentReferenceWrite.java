package dev.billing.application;

import dev.billing.infrastructure.persistence.Rows.Idempotency;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Creates and plan changes read authoritative inputs before claiming an idempotency key. */
@Component
class IdempotentReferenceWrite {
  private final IdempotencyService idempotency;
  private final TransactionTemplate write;
  private final TransactionTemplate read;

  IdempotentReferenceWrite(IdempotencyService idempotency, PlatformTransactionManager manager) {
    this.idempotency = idempotency;
    write = new TransactionTemplate(manager);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    read = new TransactionTemplate(manager);
    read.setReadOnly(true);
  }

  @Transactional(propagation = Propagation.NEVER)
  public <Facts, View> View execute(
      String key,
      String operation,
      Object command,
      Supplier<Facts> fetchReferences,
      Function<Facts, String> createResource,
      Function<String, View> loadResult) {
    Optional<String> completed = idempotency.findCompleted(key, operation, command);
    if (completed.isPresent()) {
      return read.execute(status -> loadResult.apply(completed.orElseThrow()));
    }

    Facts facts;
    try {
      facts = fetchReferences.get();
    } catch (BillingException failure) {
      // Another copy of this request may have committed while the remote lookup was in flight.
      String replay = idempotency.findCompleted(key, operation, command).orElseThrow(() -> failure);
      return read.execute(status -> loadResult.apply(replay));
    }

    return write.execute(
        status -> {
          Idempotency claim = idempotency.claim(key, operation, command);
          String resourceId = claim.resourceId;
          if (resourceId == null) {
            resourceId = createResource.apply(facts);
            idempotency.complete(claim, resourceId);
          }
          return loadResult.apply(resourceId);
        });
  }
}
