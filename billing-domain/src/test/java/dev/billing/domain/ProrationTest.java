package dev.billing.domain;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProrationTest {
  private final BillingCalendar.Period january =
      BillingCalendar.monthlyPeriod(LocalDate.of(2025, 1, 1), 0);

  @ParameterizedTest
  @CsvSource({
    "100, 200, 2025-01-01, 100.00",
    "100, 200, 2025-01-16, 51.61",
    "200, 100, 2025-01-16, -51.61",
    "100, 200, 2025-01-31, 3.23",
    "200, 100, 2025-01-31, -3.23",
    "100, 100, 2025-01-16, 0.00",
    "0, 0.01, 2025-01-16, 0.01",
    "0.01, 0, 2025-01-16, -0.01"
  })
  void chargesOnlyRemainingDaysAndRoundsOnce(
      String oldPrice, String newPrice, String date, String expected) {
    var result =
        Proration.calculate(
            new BigDecimal(oldPrice), new BigDecimal(newPrice), january, LocalDate.parse(date));

    assertEquals(new BigDecimal(expected), result);
  }

  @Test
  void roundsHalfFenAwayFromZeroForChargesAndCredits() {
    var twoDays = new BillingCalendar.Period(0, LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 3));

    assertEquals(
        new BigDecimal("0.01"),
        Proration.calculate(
            BigDecimal.ZERO, new BigDecimal("0.01"), twoDays, LocalDate.of(2025, 1, 2)));
    assertEquals(
        new BigDecimal("-0.01"),
        Proration.calculate(
            new BigDecimal("0.01"), BigDecimal.ZERO, twoDays, LocalDate.of(2025, 1, 2)));
  }

  @Test
  void usesTwentyNineDaysInLeapFebruary() {
    var period = BillingCalendar.monthlyPeriod(LocalDate.of(2024, 2, 1), 0);

    assertEquals(
        new BigDecimal("51.72"),
        Proration.calculate(
            new BigDecimal("100"), new BigDecimal("200"), period, LocalDate.of(2024, 2, 15)));
  }

  @Test
  void rejectsEffectiveDatesOutsidePeriod() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Proration.calculate(BigDecimal.ONE, BigDecimal.TEN, january, january.end()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Proration.calculate(
                BigDecimal.ONE, BigDecimal.TEN, january, january.start().minusDays(1)));
  }

  @Test
  void rejectsNegativePricesEvenWhenTheirDifferenceIsPositive() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Proration.calculate(new BigDecimal("-1"), BigDecimal.ONE, january, january.start()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Proration.calculate(BigDecimal.ONE, new BigDecimal("-1"), january, january.start()));
  }

  @Test
  void valuesDoNotDependOnBinaryFloatingPoint() {
    assertEquals(
        new BigDecimal("0.20"),
        Proration.calculate(
            new BigDecimal("0.10"), new BigDecimal("0.30"), january, january.start()));
  }
}
