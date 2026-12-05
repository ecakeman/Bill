package dev.billing.domain;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MoneyTest {
  @ParameterizedTest
  @CsvSource({"1, 1.00", "1.004, 1.00", "1.005, 1.01", "-1.005, -1.01", "0, 0.00"})
  void normalizesCnyToFenUsingHalfUp(String value, String expected) {
    assertEquals(new BigDecimal(expected), Money.amount(new BigDecimal(value)));
  }

  @Test
  void chargesSetupFeeAsSeparatePriceTimesQuantity() {
    var setup = new OneTimeFee(new BigDecimal("49.95"), new BigDecimal("3"));

    assertEquals(new BigDecimal("49.95"), setup.unitPrice());
    assertEquals(new BigDecimal("149.85"), setup.amount());
    assertEquals(new BigDecimal("149.85"), Money.lineAmount(setup.unitPrice(), setup.quantity()));
  }

  @Test
  void supportsFreeFeesAndFractionalQuantityWithoutEarlyMultiplicationRounding() {
    assertEquals(new BigDecimal("0.00"), new OneTimeFee(BigDecimal.ZERO, BigDecimal.ONE).amount());
    assertEquals(
        new BigDecimal("15.00"),
        new OneTimeFee(new BigDecimal("9.99"), new BigDecimal("1.5015")).amount());
  }

  @Test
  void rejectsNegativePricesBeforeRoundingAndNonpositiveQuantities() {
    assertThrows(IllegalArgumentException.class, () -> Money.price(new BigDecimal("-0.001")));
    assertThrows(
        IllegalArgumentException.class, () -> new OneTimeFee(new BigDecimal("-1"), BigDecimal.ONE));
    assertThrows(
        IllegalArgumentException.class, () -> new OneTimeFee(BigDecimal.ONE, BigDecimal.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () -> Money.lineAmount(BigDecimal.ONE, new BigDecimal("-1")));
  }

  @Test
  void missingMoneyIsNotSilentlyTreatedAsFree() {
    assertThrows(NullPointerException.class, () -> Money.amount(null));
    assertThrows(NullPointerException.class, () -> Money.price(null));
    assertThrows(NullPointerException.class, () -> new OneTimeFee(BigDecimal.ONE, null));
  }
}
