package dev.billing.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/** A charge or credit for replacing the monthly price during an already billed period. */
public final class Proration {
  private Proration() {}

  public static BigDecimal calculate(
      BigDecimal oldMonthly,
      BigDecimal newMonthly,
      BillingCalendar.Period period,
      LocalDate effective) {
    Objects.requireNonNull(period, "period is required");
    Objects.requireNonNull(effective, "effective date is required");
    if (!period.contains(effective)) {
      throw new IllegalArgumentException(
          "effective date must be inside [period start, period end)");
    }
    BigDecimal difference = Money.price(newMonthly).subtract(Money.price(oldMonthly));
    long remainingDays = ChronoUnit.DAYS.between(effective, period.end());
    // Multiply before dividing. Rounding a daily price first changes the eventual charge.
    return difference
        .multiply(BigDecimal.valueOf(remainingDays))
        .divide(BigDecimal.valueOf(period.days()), Money.SCALE, Money.ROUNDING);
  }
}
