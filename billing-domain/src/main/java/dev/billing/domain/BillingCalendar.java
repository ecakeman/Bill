package dev.billing.domain;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/** Monthly, date-based periods. Every boundary is calculated from the original anchor. */
public final class BillingCalendar {
  private BillingCalendar() {}

  public static Period monthlyPeriod(LocalDate anchor, int periodIndex) {
    Objects.requireNonNull(anchor, "anchor is required");
    if (periodIndex < 0) {
      throw new IllegalArgumentException("periodIndex must not be negative");
    }
    // Do not derive the end from start.plusMonths(1): February would move a 31st anchor.
    return new Period(
        periodIndex, anchor.plusMonths(periodIndex), anchor.plusMonths((long) periodIndex + 1));
  }

  public static Period periodContaining(LocalDate anchor, LocalDate date) {
    Objects.requireNonNull(anchor, "anchor is required");
    Objects.requireNonNull(date, "date is required");
    if (date.isBefore(anchor)) {
      throw new IllegalArgumentException("date must not be before the subscription anchor");
    }
    long months = ChronoUnit.MONTHS.between(YearMonth.from(anchor), YearMonth.from(date));
    if (months > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("periodIndex exceeds the supported range");
    }
    int index = (int) months;
    if (anchor.plusMonths(index).isAfter(date)) {
      index--;
    }
    return monthlyPeriod(anchor, index);
  }

  /** [start, end): the last date belongs to the following period. */
  public record Period(int index, LocalDate start, LocalDate end) {
    public Period {
      Objects.requireNonNull(start, "period start is required");
      Objects.requireNonNull(end, "period end is required");
      if (index < 0 || !start.isBefore(end)) {
        throw new IllegalArgumentException(
            "period must have a nonnegative index and positive duration");
      }
    }

    public long days() {
      return ChronoUnit.DAYS.between(start, end);
    }

    public boolean contains(LocalDate date) {
      Objects.requireNonNull(date, "date is required");
      return !date.isBefore(start) && date.isBefore(end);
    }
  }
}
