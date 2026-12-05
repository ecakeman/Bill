package dev.billing.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.billing.infrastructure.persistence.IdempotencyMapper;
import dev.billing.infrastructure.persistence.Rows.Idempotency;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class IdempotencyService {
  private final IdempotencyMapper mapper;
  private final ObjectMapper json;

  public IdempotencyService(IdempotencyMapper mapper, ObjectMapper json) {
    this.mapper = mapper;
    this.json = json;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Idempotency claim(String key, String operation, Object body) {
    if (key == null || !key.matches("[!-~]{1,128}"))
      throw new BillingException(
          400,
          "INVALID_IDEMPOTENCY_KEY",
          "Idempotency-Key must contain 1..128 printable ASCII characters without spaces");
    String hash;
    try {
      byte[] bytes =
          (operation + "\n" + json.writeValueAsString(body)).getBytes(StandardCharsets.UTF_8);
      hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
    mapper.reserve(key, hash);
    Idempotency row = mapper.lock(key);
    if (!hash.equals(row.requestHash))
      throw BillingException.conflict("Idempotency-Key was already used for a different request");
    return row;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void complete(Idempotency row, String resourceId) {
    row.resourceId = resourceId;
    mapper.updateById(row);
  }
}
