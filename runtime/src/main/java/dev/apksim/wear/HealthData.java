package dev.apksim.wear;

import android.location.Location;
import android.os.SystemClock;
import java.util.function.Consumer;

/** Health Services' data types, data points and goals as messages (DataProto). */
final class HealthData {
  private HealthData() {}

  private static final int INTERVAL = 1, SAMPLE = 2;
  private static final int DOUBLE = 1, LONG = 2, DOUBLE_ARRAY = 3;

  // Availability.DataTypeAvailability
  static final int AVAILABLE = 1, ACQUIRING = 2, UNAVAILABLE = 3, OFF_BODY = 4;
  // Availability.LocationAvailability
  static final int LOCATION_UNAVAILABLE = 1, LOCATION_NO_GNSS = 2, LOCATION_ACQUIRING = 3, LOCATION_TETHERED = 4, LOCATION_UNTETHERED = 5;

  // DataPointAccuracy.HrAccuracy.SensorStatus
  private static final int ACCURACY_HIGH = 5;

  // ComparisonType
  static final int GREATER_THAN = 1, GREATER_THAN_OR_EQUAL = 2;
  private static final int LESS_THAN = 3, LESS_THAN_OR_EQUAL = 4;

  /**
   * A data type: the client knows one by its name, and reads its values by the format and time type. A type and its
   * total or statistics over an exercise (STEPS and STEPS_TOTAL) are one message.
   */
  record Type(String name, int timeType, int format) {
    void write(Proto.Writer w) {
      w.string(1, name).varint(2, timeType).varint(3, format);
    }

    private Consumer<Proto.Writer> value(double v) {
      return w -> {
        if (format == LONG) w.varint(2, Math.round(v));
        else w.fixed64(3, v);
      };
    }
  }

  static final Type HEART_RATE = new Type("HeartRate", SAMPLE, DOUBLE);
  static final Type LOCATION = new Type("Location", SAMPLE, DOUBLE_ARRAY);
  static final Type STEPS = new Type("Steps", INTERVAL, LONG);
  static final Type DISTANCE = new Type("Distance", INTERVAL, DOUBLE);
  static final Type CALORIES = new Type("Calories", INTERVAL, DOUBLE);
  static final Type FLOORS = new Type("Floors", INTERVAL, DOUBLE);
  static final Type STEPS_DAILY = new Type("Daily Steps", INTERVAL, LONG);
  static final Type DISTANCE_DAILY = new Type("Daily Distance", INTERVAL, DOUBLE);
  static final Type CALORIES_DAILY = new Type("Daily Calories", INTERVAL, DOUBLE);
  static final Type FLOORS_DAILY = new Type("Daily Floors", INTERVAL, DOUBLE);
  /** For goals only, in seconds: an app reads the duration from the update itself. */
  static final Type ACTIVE_DURATION = new Type("Active Exercise Duration", INTERVAL, LONG);

  /** The name in a DataType message. */
  static String typeName(byte[] message) {
    Proto.Reader r = new Proto.Reader(message);
    while (r.next()) if (r.field == 1) return r.string();
    return "";
  }

  /** A heart rate measured now. */
  static Consumer<Proto.Writer> heartRate(double bpm) {
    return sample(HEART_RATE, HEART_RATE.value(bpm), a -> a.message(1, hr -> hr.varint(1, ACCURACY_HIGH)));
  }

  /** Where the watch is now: latitude, longitude, altitude and bearing, the last two NaN when the fix has none. */
  static Consumer<Proto.Writer> location(Location l) {
    return sample(LOCATION, v -> v.message(4, d -> d.fixed64(1, l.getLatitude()).fixed64(1, l.getLongitude())
            .fixed64(1, l.hasAltitude() ? l.getAltitude() : Double.NaN).fixed64(1, l.hasBearing() ? l.getBearing() : Double.NaN)),
        a -> a.message(2, e -> e.fixed64(1, l.getAccuracy())
            .fixed64(2, l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : Double.NaN)));
  }

  private static Consumer<Proto.Writer> sample(Type type, Consumer<Proto.Writer> value, Consumer<Proto.Writer> accuracy) {
    long now = SystemClock.elapsedRealtime();
    return w -> w.message(1, type::write).message(2, value).varint(3, now).varint(4, now).message(6, accuracy);
  }

  /** An amount between two times since boot. */
  static Consumer<Proto.Writer> interval(Type type, double amount, long start, long end) {
    return w -> w.message(1, type::write).message(2, type.value(amount)).varint(3, start).varint(4, end);
  }

  /** A running total between two wall-clock times. */
  static Consumer<Proto.Writer> total(Type type, double amount, long start, long end) {
    return w -> w.message(1, c -> c.varint(1, start).varint(2, end).message(3, type::write).message(4, type.value(amount)));
  }

  static Consumer<Proto.Writer> statistics(Type type, double min, double max, double average, long start, long end) {
    return w -> w.message(2, s -> s.varint(1, start).varint(2, end).message(4, type::write).message(5, type.value(min))
        .message(6, type.value(max)).message(7, type.value(average)));
  }

  static Consumer<Proto.Writer> availability(Type type, int availability) {
    return w -> w.message(1, type::write).message(2, a -> a.varint(1, availability));
  }

  static Consumer<Proto.Writer> locationAvailability(int availability) {
    return w -> w.message(1, LOCATION::write).message(2, a -> a.varint(2, availability));
  }

  /** A DataTypeCondition: a data type's value against a threshold. */
  record Condition(String type, double threshold, int comparison) {
    static Condition read(byte[] message) {
      String type = "";
      double threshold = 0;
      int comparison = 0;
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) {
        switch (r.field) {
          case 1 -> type = typeName(r.bytes);
          case 2 -> threshold = number(r.bytes);
          case 3 -> comparison = (int) r.number;
          default -> {
          }
        }
      }
      return new Condition(type, threshold, comparison);
    }

    boolean met(double value) {
      return switch (comparison) {
        case GREATER_THAN -> value > threshold;
        case GREATER_THAN_OR_EQUAL -> value >= threshold;
        case LESS_THAN -> value < threshold;
        case LESS_THAN_OR_EQUAL -> value <= threshold;
        default -> false;
      };
    }
  }

  /** A Value message that holds a number. */
  static double number(byte[] message) {
    Proto.Reader r = new Proto.Reader(message);
    while (r.next()) {
      if (r.field == 2) return r.number;
      if (r.field == 3) return Double.longBitsToDouble(r.number);
    }
    return 0;
  }
}
