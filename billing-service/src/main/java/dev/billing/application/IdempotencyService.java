package dev.billing.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.billing.infrastructure.persistence.IdempotencyMapper;
import dev.billing.infrastructure.persistence.Rows.Idempotency;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class IdempotencyService {
  private static final Pattern VALID_KEY = Pattern.compile("[!-~]{1,128}");
  private final IdempotencyMapper mapper;
  private final ObjectMapper json;

  public IdempotencyService(IdempotencyMapper mapper, ObjectMapper json) {
    this.mapper = mapper;
    this.json = json;
  }

  /** A short consistent read. Its connection is returned before any reference lookup starts. */
  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
  public Optional<String> findCompleted(String key, String operation, Object body) {
    String hash = requestHash(key, operation, body);
    Idempotency record = mapper.selectById(key);
    if (record == null) return Optional.empty();
    checkFingerprint(record, hash);
    // Normal in-flight claims are uncommitted and invisible here. A visible incomplete row
    // cannot be produced by a successful business transaction. Never treat it as a new request.
    if (record.resourceId == null || record.resourceId.isBlank()) {
      throw BillingException.inconsistent("Committed idempotency record has no result");
    }
    return Optional.of(record.resourceId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Idempotency claim(String key, String operation, Object body) {
    String hash = requestHash(key, operation, body);
    mapper.reserve(key, hash);
    Idempotency record = mapper.lock(key);
    if (record == null) throw BillingException.inconsistent("Missing reserved idempotency record");
    checkFingerprint(record, hash);
    return record;
  }

  private static void checkFingerprint(Idempotency record, String hash) {
    if (!hash.equals(record.requestHash)) {
      throw BillingException.conflict("Idempotency-Key was already used for a different request");
    }
  }

  private String requestHash(String key, String operation, Object body) {
    if (key == null || !VALID_KEY.matcher(key).matches()) {
      throw new BillingException(
          400,
          "INVALID_IDEMPOTENCY_KEY",
          "Idempotency-Key must contain 1..128 printable ASCII characters without spaces");
    }
    // Keep the original on-disk fingerprint format: operation, newline, Jackson command JSON.
    try {
      byte[] bytes =
          (operation + "\n" + json.writeValueAsString(body)).getBytes(StandardCharsets.UTF_8);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
      throw new IllegalStateException("Cannot fingerprint the idempotent request", ex);
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void complete(Idempotency row, String resourceId) {
    row.resourceId = resourceId;
    if (mapper.updateById(row) != 1) {
      throw BillingException.inconsistent("Cannot complete the reserved idempotency record");
    }
  }
}
