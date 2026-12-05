package dev.billing.domain;

import java.math.BigDecimal;
import java.util.Objects;

/** An independently billable setup fee or other one-time charge. */
public record OneTimeFee(BigDecimal unitPrice, BigDecimal quantity) {
  public OneTimeFee {
    unitPrice = Money.price(unitPrice);
    Objects.requireNonNull(quantity, "quantity is required");
    if (quantity.signum() <= 0) {
      throw new IllegalArgumentException("quantity must be positive");
    }
  }

  public BigDecimal amount() {
    return Money.lineAmount(unitPrice, quantity);
  }
}
