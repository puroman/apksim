package dev.apksim.wear;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.Answers;
import dev.apksim.ExternalBinders;
import dev.apksim.LocationSim;
import dev.apksim.Sensors;
import dev.apksim.SimClock;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.robolectric.RuntimeEnvironment;

/**
 * Health Services on a watch: the com.google.android.wearable.healthservices app that androidx.health.services.client
 * binds. Without it the client's futures never complete, so an app waits on its first capability check for ever.
 *
 * <p>Each client class binds a service of its own, by action, with an AIDL interface of its own: requests, replies and
 * events are protobuf messages, each a byte array in the Parcel. The transaction codes and message fields here are
 * those of health-services-client 1.0.0 and 1.1.0, which are the same.
 *
 * <p>Registered for a watch only ({@link ExternalBinders}); each Binder is made at the first bind, and no other device
 * loads this class. Values are the device's ({@link Sensors}, {@link LocationSim}): `sensor heart-rate 72` reaches a sensor
 * listener and Health Services alike.
 */
public final class HealthServices {
  static final String PACKAGE = "com.google.android.wearable.healthservices";
  static final String AIDL = "androidx.health.services.client.impl.";

  private static boolean registered;
  private static volatile boolean present;
  private static MeasureService measure;
  private static ExerciseService exercise;
  private static PassiveService passive;
  private static final Today today = new Today();
  private static Location fix;
  private static float heartRate, steps;  // as last heard
  private static int heartRateAvailability;
  /** `whs heart-rate` and `whs gps`: an availability the sensor itself does not give, 0 while it is the sensor's. */
  private static volatile int heartRateSet, gpsSet;

  private static volatile boolean asleep;  // `whs asleep`
  private static volatile Activity activity = new Activity(Activity.PASSIVE, null, 0);

  /** What the wearer is doing (UserActivityState), the ExerciseInfo while it is an exercise, and since when. */
  record Activity(int state, byte[] exercise, long since) {
    static final int EXERCISE = 1, PASSIVE = 2, ASLEEP = 3;

    boolean same(Activity a) {
      return state == a.state && Arrays.equals(exercise, a.exercise);
    }
  }

  private HealthServices() {}

  /** The device is a watch, or (the `device` command) no longer one: a client that is bound by then hears nothing more. */
  public static synchronized void install(boolean watch) {
    present = watch;
    if (watch && exercise != null) exercise.tickAgain();
    if (!watch || registered) return;
    registered = true;
    register("hs.measureclient.BIND", "MeasureService", HealthServices::measure);
    register("hs.exerciseclient.BIND", "ExerciseService", HealthServices::exercise);
    register("hs.passiveclient.BIND", "PassiveMonitoringService", HealthServices::passive);
    activity = new Activity(Activity.PASSIVE, null, SimClock.currentTimeMillis());
    heartRate = heartRate();
    heartRateAvailability = heartRateAvailability();
    steps = Sensors.steps();
    Sensors.onBody(HealthServices::bodyChanged);
    LocationSim.onFix(HealthServices::located);
  }

  /** Whether the device is a watch now. */
  static boolean present() {
    return present;
  }

  private static void register(String action, String service, Supplier<IBinder> binder) {
    ExternalBinders.registerLasting(new ComponentName(PACKAGE, PACKAGE + "." + service),
        i -> present && action.equals(i.getAction()) && forPackage(i), i -> binder.get());
  }

  private static boolean forPackage(Intent i) {
    return i.getPackage() == null || PACKAGE.equals(i.getPackage());
  }

  private static synchronized IBinder measure() {
    if (measure == null) measure = new MeasureService();
    return measure;
  }

  private static synchronized IBinder exercise() {
    if (exercise == null) {
      exercise = new ExerciseService();
      exercise.located(fix(), locationAvailability());
    }
    return exercise;
  }

  private static synchronized IBinder passive() {
    if (passive == null) passive = new PassiveService(today);
    return passive;
  }

  /** `sensor heart-rate`, `sensor steps` or `sensor reset`. */
  private static void bodyChanged(boolean reset) {
    MeasureService m;
    ExerciseService e;
    PassiveService p;
    float bpm = heartRate(), before, walked;
    int availability = heartRateAvailability(), availabilityBefore;
    synchronized (HealthServices.class) {
      m = measure;
      e = exercise;
      p = passive;
      before = heartRate;
      heartRate = bpm;
      availabilityBefore = heartRateAvailability;
      heartRateAvailability = availability;
      walked = reset ? 0 : Sensors.steps() - steps;
      steps = Sensors.steps();
      if (!present) return;
    }
    if (Float.compare(bpm, before) != 0 || availability != availabilityBefore) {
      if (m != null) m.heartRateChanged();
      if (e != null) e.heartRateChanged(availability != availabilityBefore);
      if (p != null && !Float.isNaN(bpm)) p.heartRateChanged();
    }
    if (walked > 0) add(HealthData.STEPS, walked);
  }

  /** The device moved, or (null) has no location any more. */
  private static void located(Location l) {
    synchronized (HealthServices.class) {
      fix = l;
    }
    locationChanged();
  }

  private static void locationChanged() {
    ExerciseService e;
    Location l;
    int availability;
    synchronized (HealthServices.class) {
      e = present ? exercise : null;
      l = fix();
      availability = locationAvailability();
    }
    if (e != null) e.located(l, availability);
  }

  /** The heart rate, NaN while there is no reading. */
  static float heartRate() {
    return heartRateSet == 0 ? Sensors.heartRate() : Float.NaN;
  }

  static int heartRateAvailability() {
    int set = heartRateSet;
    return set != 0 ? set : Float.isNaN(Sensors.heartRate()) ? HealthData.ACQUIRING : HealthData.AVAILABLE;
  }

  /** The device's place, null while its GPS has none. */
  private static Location fix() {
    return gpsSet == 0 || gpsSet == HealthData.LOCATION_TETHERED ? fix : null;
  }

  private static int locationAvailability() {
    if (gpsSet != 0 && gpsSet != HealthData.LOCATION_TETHERED) return gpsSet;
    return fix == null ? HealthData.LOCATION_ACQUIRING : gpsSet != 0 ? gpsSet : HealthData.LOCATION_UNTETHERED;
  }

  static Activity activity() {
    return activity;
  }

  /** An exercise began or ended, or the wearer fell asleep or woke. No service's lock is held. */
  static void activityChanged() {
    PassiveService p;
    synchronized (HealthServices.class) {
      byte[] doing = exercise == null ? null : exercise.doing();
      Activity now = new Activity(doing != null ? Activity.EXERCISE : asleep ? Activity.ASLEEP : Activity.PASSIVE, doing,
          SimClock.currentTimeMillis());
      if (now.same(activity)) return;
      activity = now;
      p = present ? passive : null;
    }
    if (p != null) p.activityChanged();
  }

  /** The app lost a permission (`permission revoke`, `permission reset`). */
  public static void permissionLost() {
    MeasureService m;
    PassiveService p;
    synchronized (HealthServices.class) {
      m = measure;
      p = passive;
    }
    if (m != null && !Sensors.heartRatePermitted()) m.close();
    if (p != null) p.permissionLost();
  }

  /** Steps, metres, calories or floors: for the exercise in progress, and for the day. */
  private static void add(HealthData.Type type, double amount) {
    ExerciseService e;
    synchronized (HealthServices.class) {
      e = exercise;
    }
    if (e != null) e.add(type, amount);
    addToDay(type, amount);
  }

  static void addToDay(HealthData.Type type, double amount) {
    PassiveService p;
    synchronized (HealthServices.class) {
      today.add(type, amount);
      p = passive;
    }
    if (p != null) p.did(type, amount);
  }

  /**
   * whs: the exercise in progress and the day. whs distance METRES | calories KCAL | floors N: covered, burned or climbed
   * now, on top of what there was (steps are `sensor steps +N`, and a moving `location` covers distance by itself).
   * whs heart-rate off-body|unavailable|auto and whs gps unavailable|no-gnss|acquiring|tethered|auto: why a watch has no
   * reading or place, or that its place is the phone's; auto is what `sensor heart-rate` and `location` give.
   * whs asleep | awake: the wearer. whs fall: they fell, just now.
   */
  public static String command(String[] a) {
    if (a.length == 1) {
      ExerciseService e;
      synchronized (HealthServices.class) {
        e = exercise;
      }
      return (e == null ? "exercise none" : e.describe()) + String.format(Locale.ROOT,
          " | today steps=%d distance=%.1fm calories=%.1fkcal floors=%.1f", Math.round(today.total(HealthData.STEPS)),
          today.total(HealthData.DISTANCE), today.total(HealthData.CALORIES), today.total(HealthData.FLOORS))
          + describe("heart-rate", HEART_RATE_WORDS, heartRateSet) + describe("gps", GPS_WORDS, gpsSet)
          + (asleep ? " | asleep" : "");
    }
    if (a.length == 2) {
      switch (a[1]) {
        case "asleep", "awake" -> {
          asleep = a[1].equals("asleep");
          activityChanged();
          return "ok";
        }
        case "fall" -> {
          PassiveService p;
          synchronized (HealthServices.class) {
            p = passive;
          }
          if (p != null) p.fell();
          return "ok";
        }
        default -> {
          return Answers.failed(USAGE);
        }
      }
    }
    if (a.length == 3 && (a[1].equals("heart-rate") || a[1].equals("gps"))) return availability(a[1].equals("gps"), a[2]);
    HealthData.Type type = a.length != 3 ? null : switch (a[1]) {
      case "distance" -> HealthData.DISTANCE;
      case "calories" -> HealthData.CALORIES;
      case "floors" -> HealthData.FLOORS;
      default -> null;
    };
    double amount = -1;
    try {
      if (type != null) amount = Double.parseDouble(a[2]);
    } catch (NumberFormatException e) {
      // answered below
    }
    if (!(amount >= 0 && amount <= 1e9)) return Answers.failed(USAGE);
    add(type, amount);
    return "ok";
  }

  private static final String USAGE = "error: usage: whs [distance METRES | calories KCAL | floors N"
      + " | heart-rate off-body|unavailable|auto | gps unavailable|no-gnss|acquiring|tethered|auto | asleep | awake | fall]";

  private static final Map<String, Integer> HEART_RATE_WORDS = Map.of("auto", 0, "unavailable", HealthData.UNAVAILABLE,
      "off-body", HealthData.OFF_BODY);
  private static final Map<String, Integer> GPS_WORDS = Map.of("auto", 0, "unavailable", HealthData.LOCATION_UNAVAILABLE,
      "no-gnss", HealthData.LOCATION_NO_GNSS, "acquiring", HealthData.LOCATION_ACQUIRING, "tethered", HealthData.LOCATION_TETHERED);

  private static String availability(boolean gps, String word) {
    Integer set = (gps ? GPS_WORDS : HEART_RATE_WORDS).get(word);
    if (set == null) return Answers.failed(USAGE);
    if (gps) {
      gpsSet = set;
      locationChanged();
    } else {
      heartRateSet = set;
      bodyChanged(false);
    }
    return "ok";
  }

  /** What `whs heart-rate` or `whs gps` set, for `whs`. */
  private static String describe(String sensor, Map<String, Integer> words, int set) {
    if (set == 0) return "";
    for (var w : words.entrySet()) if (w.getValue() == set) return " | " + sensor + " " + w.getKey();
    return "";
  }

  /**
   * Between tests, with ExternalBinders.clear(): the next test's setup registers again. The services stay, emptied: the
   * client is a static of the app's, which the next test shares, and goes on with the Binder it has.
   */
  public static synchronized void reset() {
    registered = false;  // `present` stays, for a bind made before the next setup: ExternalBinders keeps it until then
    if (measure != null) measure.close();
    if (exercise != null) exercise.close();
    if (passive != null) passive.close();
    today.clear();
    fix = null;
    heartRateSet = gpsSet = 0;
    asleep = false;
    Sensors.onBody(null);
    LocationSim.onFix(null);
  }

  /** What Health Services' interfaces have in common. */
  abstract static class Service extends Binder {
    private final String descriptor;

    Service(String name) {
      descriptor = AIDL + name;
    }

    @Override
    protected final boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(descriptor);
        return true;
      }
      if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
      data.enforceInterface(descriptor);
      if (call(code, data, reply)) return true;
      System.err.println("[apksim] health services: " + descriptor + " call " + code + " is not supported");
      return super.onTransact(code, data, reply, flags);
    }

    /** Answers one call, or returns false for a call it does not know. */
    abstract boolean call(int code, Parcel data, Parcel reply) throws RemoteException;

    /** A nullable message parameter. */
    static byte[] message(Parcel data) {
      return data.readInt() == 0 ? null : data.createByteArray();
    }

    static void answer(Parcel reply, byte[] message) {
      reply.writeNoException();
      reply.writeInt(1);
      reply.writeByteArray(message);
    }

    /** Completes a call's IStatusCallback: with success, or failure when there is an error. */
    static void status(IBinder callback, String error) {
      if (callback == null) return;
      Parcel p = Parcel.obtain();
      try {
        p.writeInterfaceToken(AIDL + "internal.IStatusCallback");
        if (error != null) p.writeString(error);
        send(callback, error == null ? 1 : 2, p);
      } finally {
        p.recycle();
      }
    }

    /**
     * What clients are told, in the order it was added whichever threads add it: add with the service's lock held, and call
     * {@link #send} without it, since a client's executor may run the app's code, which may wait for a call to the service.
     */
    static final class Outbox {
      private final ArrayDeque<Runnable> events = new ArrayDeque<>();
      private boolean sending;

      synchronized void add(Runnable event) {
        events.add(event);
      }

      /** Whether an event is on its way: one more added now waits for the app's code that hears it. */
      synchronized boolean sending() {
        return sending;
      }

      /** Returns with everything sent, or left to the thread that is sending. */
      void send() {
        while (true) {
          Runnable event;
          synchronized (this) {
            if (sending || events.isEmpty()) return;
            sending = true;
            event = events.poll();
          }
          try {
            event.run();
          } finally {
            synchronized (this) {
              sending = false;
            }
          }
        }
      }
    }

    /** Sends an event message to one of the client's callback interfaces. */
    static void event(IBinder callback, String name, int code, byte[] message) {
      Parcel p = Parcel.obtain();
      try {
        p.writeInterfaceToken(AIDL + name);
        p.writeInt(1);
        p.writeByteArray(message);
        send(callback, code, p);
      } finally {
        p.recycle();
      }
    }

    /**
     * One-way, as the client declares them. The client hands the event to the app's executor; what an executor that
     * runs it at once lets the app throw is logged and dropped, as on a device's binder thread.
     */
    private static void send(IBinder callback, int code, Parcel p) {
      try {
        callback.transact(code, p, null, FLAG_ONEWAY);
      } catch (RemoteException | RuntimeException e) {
        System.err.println("[apksim] health services: a callback threw");
        e.printStackTrace();
      }
    }
  }

  /**
   * The client's failure for a permission the app lacks: it makes a SecurityException of a message that starts with
   * "Missing permissions", and a HealthServicesException of any other.
   */
  static String missing(String permission) {
    return "Missing permissions: " + permission;
  }

  /** The failure for the first of these data types that the app may not have, or null. */
  static String missing(Set<String> types) {
    for (String t : types) {
      if (t.equals(HealthData.HEART_RATE.name())) {
        if (!Sensors.heartRatePermitted()) return missing(Sensors.heartRatePermission());
        continue;
      }
      String permission = t.equals(HealthData.LOCATION.name()) ? "android.permission.ACCESS_FINE_LOCATION"
          : "android.permission.ACTIVITY_RECOGNITION";
      if (RuntimeEnvironment.getApplication().checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
        return missing(permission);
      }
    }
    return null;
  }
}
