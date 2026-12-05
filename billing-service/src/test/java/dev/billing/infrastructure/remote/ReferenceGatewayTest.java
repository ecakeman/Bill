package dev.billing.infrastructure.remote;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.billing.application.BillingException;
import dev.billing.infrastructure.remote.RemoteModels.*;
import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.codec.Decoder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

/** A real socket verifies Feign's timeout plus bounded retries and Resilience4j's circuit. */
class ReferenceGatewayTest {
  interface Probe {
    @feign.RequestLine("GET /customer")
    Envelope<Customer> customer();

    @feign.RequestLine("GET /catalog")
    Envelope<Plan> plan();
  }

  private HttpServer server;
  private ExecutorService executor;
  private AtomicInteger requests;

  private ReferenceGateway gateway(int status, long delay) throws IOException {
    requests = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    executor = Executors.newCachedThreadPool();
    server.setExecutor(executor);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          try {
            if (delay > 0) Thread.sleep(delay);
            byte[] data = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, data.length);
            exchange.getResponseBody().write(data);
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          } catch (IOException ignored) {
            /* client timed out */
          } finally {
            exchange.close();
          }
        });
    server.start();
    Decoder decoder =
        (response, type) ->
            new Envelope<>(new Customer("cus_demo", "Demo", "demo@example.test", true));
    Probe probe =
        Feign.builder()
            .decoder(decoder)
            .retryer(Retryer.NEVER_RETRY)
            .options(
                new Request.Options(100, TimeUnit.MILLISECONDS, 100, TimeUnit.MILLISECONDS, true))
            .target(Probe.class, "http://127.0.0.1:" + server.getAddress().getPort());
    return new ReferenceGateway(id -> probe.customer(), id -> probe.plan(), 10);
  }

  @AfterEach
  void cleanup() {
    if (server != null) server.stop(0);
    if (executor != null) executor.shutdownNow();
  }

  @Test
  void timeoutIsBoundedRetriedTwiceAndThenCircuitRejectsWithoutNetwork() throws Exception {
    var gateway = gateway(200, 800);
    assertTimeout(
        Duration.ofSeconds(3),
        () -> {
          assertEquals(
              503,
              assertThrows(BillingException.class, () -> gateway.customer("cus_demo")).status());
          assertEquals(2, requests.get());
          assertEquals(
              503,
              assertThrows(BillingException.class, () -> gateway.customer("cus_demo")).status());
          assertEquals(4, requests.get());
          assertEquals(
              503,
              assertThrows(BillingException.class, () -> gateway.customer("cus_demo")).status());
          assertEquals(4, requests.get(), "Open circuit must not issue a fifth HTTP request");
        });
  }

  @Test
  void missingReferenceIsNotRetried() throws Exception {
    var gateway = gateway(404, 0);
    assertEquals(
        422, assertThrows(BillingException.class, () -> gateway.customer("cus_demo")).status());
    assertEquals(1, requests.get());
  }

  @Test
  void serverFailureGetsOnlyOneRetry() throws Exception {
    var gateway = gateway(503, 0);
    assertEquals(
        503, assertThrows(BillingException.class, () -> gateway.customer("cus_demo")).status());
    assertEquals(2, requests.get());
  }

  @Test
  void successfulReadDoesNotRetry() throws Exception {
    var gateway = gateway(200, 0);
    assertEquals("cus_demo", gateway.customer("cus_demo").id());
    assertEquals(1, requests.get());
  }
}
