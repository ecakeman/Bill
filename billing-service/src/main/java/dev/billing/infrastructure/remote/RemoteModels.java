package dev.billing.infrastructure.remote;

import java.math.BigDecimal;

public final class RemoteModels {
  private RemoteModels() {}

  public record Envelope<T>(T data) {}

  public record Customer(String id, String name, String email, boolean active) {}

  public record Plan(
      String id,
      String name,
      String version,
      String currency,
      BigDecimal price,
      BigDecimal setupFee,
      String billingPeriod,
      boolean active) {}
}
