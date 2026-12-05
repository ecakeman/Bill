package dev.billing.domain;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BillingCalendarTest {
  @ParameterizedTest
  @CsvSource({
    "2025-01-31, 0, 2025-01-31, 2025-02-28",
    "2025-01-31, 1, 2025-02-28, 2025-03-31",
    "2025-01-31, 2, 2025-03-31, 2025-04-30",
    "2025-01-31, 3, 2025-04-30, 2025-05-31",
    "2024-01-31, 0, 2024-01-31, 2024-02-29",
    "2024-01-31, 1, 2024-02-29, 2024-03-31",
    "2025-01-30, 1, 2025-02-28, 2025-03-30",
    "2025-02-28, 1, 2025-03-28, 2025-04-28",
    "2024-02-29, 12, 2025-02-28, 2025-03-29",
    "2025-11-30, 1, 2025-12-30, 2026-01-30",
    "2025-12-31, 1, 2026-01-31, 2026-02-28",
    "2025-06-15, 1, 2025-07-15, 2025-08-15"
  })
  void calculatesEveryBoundaryFromOriginalDay(String anchor, int index, String start, String end) {
    var period = BillingCalendar.monthlyPeriod(LocalDate.parse(anchor), index);

    assertEquals(index, period.index());
    assertEquals(LocalDate.parse(start), period.start());
    assertEquals(LocalDate.parse(end), period.end());
  }

  @ParameterizedTest
  @CsvSource({
    "2025-01-31, 0",
    "2025-02-01, 0",
    "2025-02-27, 0",
    "2025-02-28, 1",
    "2025-03-01, 1",
    "2025-03-30, 1",
    "2025-03-31, 2",
    "2025-04-30, 3",
    "2026-01-31, 12"
  })
  void selectsPeriodUsingHalfOpenBoundaries(String date, int index) {
    var anchor = LocalDate.of(2025, 1, 31);
    var value = LocalDate.parse(date);
    var actual = BillingCalendar.periodContaining(anchor, value);

    assertEquals(BillingCalendar.monthlyPeriod(anchor, index), actual);
    assertTrue(actual.contains(value));
  }

  @Test
  void countsActualDaysRatherThanFixedThirtyDays() {
    assertEquals(28, BillingCalendar.monthlyPeriod(LocalDate.of(2025, 1, 31), 0).days());
    assertEquals(29, BillingCalendar.monthlyPeriod(LocalDate.of(2024, 1, 31), 0).days());
    assertEquals(31, BillingCalendar.monthlyPeriod(LocalDate.of(2025, 1, 31), 1).days());
  }

  @Test
  void excludesEndAndIncludesStart() {
    var period = BillingCalendar.monthlyPeriod(LocalDate.of(2025, 1, 31), 0);

    assertTrue(period.contains(period.start()));
    assertFalse(period.contains(period.end()));
    assertFalse(period.contains(period.start().minusDays(1)));
  }

  @Test
  void rejectsDatesBeforeSubscriptionAndNegativeIndex() {
    var anchor = LocalDate.of(2025, 1, 31);

    assertThrows(IllegalArgumentException.class, () -> BillingCalendar.monthlyPeriod(anchor, -1));
    assertThrows(
        IllegalArgumentException.class,
        () -> BillingCalendar.periodContaining(anchor, anchor.minusDays(1)));
    assertThrows(
        IllegalArgumentException.class, () -> new BillingCalendar.Period(0, anchor, anchor));
    assertThrows(
        IllegalArgumentException.class,
        () -> new BillingCalendar.Period(0, anchor, anchor.minusDays(1)));
  }
}
