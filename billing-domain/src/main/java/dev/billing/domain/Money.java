package dev.billing.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** CNY amounts. Negative amounts are allowed for credits, but prices cannot be negative. */
public final class Money {
  public static final String CURRENCY = "CNY";
  public static final int SCALE = 2;
  public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

  private Money() {}

  public static BigDecimal amount(BigDecimal amount) {
    return Objects.requireNonNull(amount, "amount is required").setScale(SCALE, ROUNDING);
  }

  public static BigDecimal price(BigDecimal price) {
    Objects.requireNonNull(price, "price is required");
    if (price.signum() < 0) {
      throw new IllegalArgumentException("price must not be negative");
    }
    return amount(price);
  }

  public static BigDecimal lineAmount(BigDecimal unitPrice, BigDecimal quantity) {
    Objects.requireNonNull(quantity, "quantity is required");
    if (quantity.signum() <= 0) {
      throw new IllegalArgumentException("quantity must be positive");
    }
    return amount(price(unitPrice).multiply(quantity));
  }
}
