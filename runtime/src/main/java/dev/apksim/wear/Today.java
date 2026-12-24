package dev.apksim.wear;

import android.os.SystemClock;
import dev.apksim.SimClock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;

/** What the wearer did since midnight, local time by the app's clock (`clock`, `timezone`). */
final class Today {
  private LocalDate day;  // of the totals; null before the first use
  private final Map<String, Double> totals = new HashMap<>();

  static LocalDate date() {
    return now().toLocalDate();
  }

  private static ZonedDateTime now() {
    return Instant.ofEpochMilli(SimClock.currentTimeMillis()).atZone(ZoneId.systemDefault());
  }

  synchronized void add(HealthData.Type type, double amount) {
    roll();
    totals.merge(type.name(), amount, Double::sum);
  }

  synchronized double total(HealthData.Type type) {
    roll();
    return totals.getOrDefault(type.name(), 0.0);
  }

  /** Between tests. */
  synchronized void clear() {
    day = null;
    totals.clear();
  }

  private void roll() {
    LocalDate now = date();
    if (now.equals(day)) return;
    day = now;
    totals.clear();
  }

  /** Midnight as a time since boot; the boot itself when that was later. */
  static long start() {
    ZonedDateTime now = now();
    long since = java.time.Duration.between(now.toLocalDate().atStartOfDay(now.getZone()), now).toMillis();
    return Math.max(0, SystemClock.elapsedRealtime() - since);
  }
}
