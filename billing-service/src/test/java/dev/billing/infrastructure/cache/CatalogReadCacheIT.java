package dev.billing.infrastructure.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.billing.application.BillingException;
import dev.billing.application.CatalogQueryService;
import dev.billing.application.Models.PlanView;
import dev.billing.infrastructure.remote.CatalogClient;
import dev.billing.infrastructure.remote.CustomerClient;
import dev.billing.infrastructure.remote.ReferenceGateway;
import dev.billing.infrastructure.remote.RemoteModels.Envelope;
import dev.billing.infrastructure.remote.RemoteModels.Plan;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Real Redis, isolated from MySQL. Reference HTTP responses are explicit test fixtures. */
@Testcontainers
class CatalogReadCacheIT {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

  private static final String PLAN_ID = "plan_basic";
  private static final String KEY = CatalogReadCache.KEY_PREFIX + PLAN_ID;
  private LettuceConnectionFactory connection;
  private StringRedisTemplate redis;
  private ObjectMapper json;
  private ReferenceGateway references;
  private CatalogReadCache cache;
  private CatalogQueryService query;

  @BeforeEach
  void setup() {
    var configuration =
        new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
    var client =
        LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofMillis(200))
            .shutdownTimeout(Duration.ZERO)
            .build();
    connection = new LettuceConnectionFactory(configuration, client);
    connection.afterPropertiesSet();
    connection.start();
    redis = new StringRedisTemplate(connection);
    redis.afterPropertiesSet();
    redis.delete(KEY);
    json = new ObjectMapper();
    references = mock(ReferenceGateway.class);
    when(references.plan(PLAN_ID)).thenReturn(plan("v1", "99.00"));
    cache = new CatalogReadCache(redis, json, Duration.ofMinutes(5));
    query = new CatalogQueryService(cache, references);
  }

  @AfterEach
  void cleanup() {
    if (connection != null) connection.destroy();
  }

  @Test
  void missPopulatesBillingCacheHitAvoidsRemoteCallAndEvictionLoadsCurrentPrice() {
    PlanView first = query.plan(PLAN_ID);
    assertEquals(new BigDecimal("99.00"), first.price());
    assertNotNull(redis.opsForValue().get(KEY));
    Long ttl = redis.getExpire(KEY);
    assertNotNull(ttl);
    assertTrue(ttl > 0 && ttl <= 300, "Display cache must have a five-minute TTL");

    when(references.plan(PLAN_ID)).thenReturn(plan("v2", "119.00"));
    assertEquals(first, query.plan(PLAN_ID));
    verify(references, times(1)).plan(PLAN_ID);

    redis.delete(KEY);
    PlanView current = query.plan(PLAN_ID);
    assertEquals(new BigDecimal("119.00"), current.price());
    assertEquals("v2", current.version());
    verify(references, times(2)).plan(PLAN_ID);
  }

  @Test
  void malformedNullMismatchedAndIncompleteCacheEntriesFallBackAndAreReplaced() throws Exception {
    Plan missingPrice =
        new Plan(PLAN_ID, "Basic", "v1", "CNY", null, BigDecimal.ZERO, "MONTHLY", true);
    Plan wrongIdentity =
        new Plan(
            "another-plan",
            "Basic",
            "v1",
            "CNY",
            new BigDecimal("1.00"),
            BigDecimal.ZERO,
            "MONTHLY",
            true);
    Plan wrongCurrency =
        new Plan(
            PLAN_ID,
            "Basic",
            "v1",
            "USD",
            new BigDecimal("1.00"),
            BigDecimal.ZERO,
            "MONTHLY",
            true);
    List<String> broken =
        List.of(
            "not-json",
            "null",
            "{}",
            json.writeValueAsString(missingPrice),
            json.writeValueAsString(wrongIdentity),
            json.writeValueAsString(wrongCurrency));
    for (String payload : broken) {
      redis.opsForValue().set(KEY, payload);
      assertEquals(expectedBasicPlanView(), query.plan(PLAN_ID));
      assertEquals(plan("v1", "99.00"), json.readValue(redis.opsForValue().get(KEY), Plan.class));
    }
    verify(references, times(broken.size())).plan(PLAN_ID);
  }

  @Test
  void pausedRedisUsesAuthoritativeReferenceAndWriteBackFailureDoesNotFailRead() {
    REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    try {
      assertTimeout(
          Duration.ofSeconds(3), () -> assertEquals(expectedBasicPlanView(), query.plan(PLAN_ID)));
      verify(references, times(1)).plan(PLAN_ID);
    } finally {
      REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
    }
  }

  @Test
  void cacheMissAndUnavailableAuthorityFailWithoutInventedPrice() {
    when(references.plan(PLAN_ID))
        .thenThrow(new BillingException(503, "DEPENDENCY_UNAVAILABLE", "Catalog unavailable"));
    var failure = assertThrows(BillingException.class, () -> query.plan(PLAN_ID));
    assertEquals(503, failure.status());
    assertNull(redis.opsForValue().get(KEY));
  }

  @Test
  void authoritativeGatewayIgnoresStaleDisplayCacheUsedByQueries() {
    cache.put(plan("v1", "99.00"));
    CatalogClient catalog = mock(CatalogClient.class);
    Plan current = plan("v2", "119.00");
    when(catalog.current(PLAN_ID)).thenReturn(new Envelope<>(current));
    ReferenceGateway authority = new ReferenceGateway(mock(CustomerClient.class), catalog, 10);
    CatalogQueryService browser = new CatalogQueryService(cache, authority);

    assertEquals(new BigDecimal("99.00"), browser.plan(PLAN_ID).price());
    verifyNoInteractions(catalog);
    assertEquals(current, authority.plan(PLAN_ID));
    verify(catalog, times(1)).current(PLAN_ID);
    assertEquals(new BigDecimal("99.00"), browser.plan(PLAN_ID).price());
  }

  private static Plan plan(String version, String price) {
    return new Plan(
        PLAN_ID,
        "Basic",
        version,
        "CNY",
        new BigDecimal(price),
        new BigDecimal("10.00"),
        "MONTHLY",
        true);
  }

  private static PlanView expectedBasicPlanView() {
    return new PlanView(
        PLAN_ID,
        "Basic",
        "v1",
        "CNY",
        new BigDecimal("99.00"),
        new BigDecimal("10.00"),
        "MONTHLY",
        true);
  }
}
