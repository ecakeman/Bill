package dev.billing.infrastructure.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Billing-owned cache for catalog display only. Never a source for financial snapshots. */
@Component
public class CatalogReadCache {
  public static final String KEY_PREFIX = "billing:catalog:v1:";
  private static final Logger log = LoggerFactory.getLogger(CatalogReadCache.class);
  private static final BigDecimal MAX_PRICE = new BigDecimal("9999999999.99");
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final Duration ttl;

  public CatalogReadCache(
      StringRedisTemplate redis,
      ObjectMapper json,
      @Value("${billing.catalog-cache-ttl:PT5M}") Duration ttl) {
    if (ttl == null || ttl.isNegative() || ttl.isZero()) {
      throw new IllegalArgumentException("Catalog cache TTL must be positive");
    }
    this.redis = redis;
    this.json = json;
    this.ttl = ttl;
  }

  public Optional<Plan> get(String id) {
    try {
      String encoded = redis.opsForValue().get(KEY_PREFIX + id);
      if (encoded == null) return Optional.empty();
      Plan plan = json.readValue(encoded, Plan.class);
      if (!valid(id, plan)) {
        log.warn("Ignoring invalid catalog display cache entry");
        return Optional.empty();
      }
      return Optional.of(plan);
    } catch (RuntimeException | JsonProcessingException ex) {
      log.warn(
          "Catalog display cache unavailable; reading Catalog service: {}",
          ex.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  public void put(Plan plan) {
    try {
      redis.opsForValue().set(KEY_PREFIX + plan.id(), json.writeValueAsString(plan), ttl);
    } catch (RuntimeException | JsonProcessingException ex) {
      log.warn("Catalog display cache write unavailable: {}", ex.getClass().getSimpleName());
    }
  }

  private boolean valid(String id, Plan plan) {
    return plan != null
        && id.equals(plan.id())
        && plan.active()
        && plan.name() != null
        && !plan.name().isBlank()
        && plan.name().length() <= 200
        && plan.version() != null
        && !plan.version().isBlank()
        && plan.version().length() <= 64
        && "CNY".equals(plan.currency())
        && "MONTHLY".equals(plan.billingPeriod())
        && validPrice(plan.price())
        && validPrice(plan.setupFee());
  }

  private boolean validPrice(BigDecimal amount) {
    return amount != null
        && amount.signum() >= 0
        && amount.scale() <= 2
        && amount.compareTo(MAX_PRICE) <= 0;
  }
}
