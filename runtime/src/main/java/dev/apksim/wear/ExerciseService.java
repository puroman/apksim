package dev.apksim.wear;

import android.location.Location;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.Sensors;
import dev.apksim.SimClock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * ExerciseClient's service: one exercise at a time, prepared, started, paused, resumed and ended by the app, with an
 * update at each of those, at each new value and once a second while it is active. Its totals are what the device did
 * while it was active: steps (`sensor steps`), distance (location fixes, `whs distance`) and calories (`whs calories`).
 */
final class ExerciseService extends HealthServices.Service {
  private static final int GET_API_VERSION = 1, START = 2, PAUSE = 3, RESUME = 4, END = 5, MARK_LAP = 6, GET_CURRENT_INFO = 7,
      SET_LISTENER = 8, CLEAR_LISTENER = 9, ADD_GOAL = 10, OVERRIDE_AUTO_PAUSE = 11, GET_CAPABILITIES = 12, FLUSH = 13,
      REMOVE_GOAL = 14, PREPARE = 15;

  /** The client asks for version 3 or more before it calls for type configs, batching modes or debounced goals. */
  private static final int API_VERSION = 2;

  // ExerciseState
  private static final int NONE = 0, ACTIVE = 2, PAUSED = 4, PREPARING = 15, ENDED = 18;
  // ExerciseEndReason
  private static final int USER_END = 4, SUPERSEDED = 5;
  // ExerciseTrackedStatus
  private static final int OWNED_IN_PROGRESS = 2, NONE_IN_PROGRESS = 3;

  /** ExerciseType's ids: biking, hiking, running, running on a treadmill, walking, workout. */
  private static final Map<Integer, String> EXERCISES = new LinkedHashMap<>();

  static {
    EXERCISES.put(8, "biking");
    EXERCISES.put(37, "hiking");
    EXERCISES.put(55, "running");
    EXERCISES.put(56, "treadmill");
    EXERCISES.put(79, "walking");
    EXERCISES.put(82, "workout");
  }

  private static final List<HealthData.Type> TOTALS = List.of(HealthData.STEPS, HealthData.DISTANCE, HealthData.CALORIES);
  private static final List<HealthData.Type> GOALS = List.of(HealthData.STEPS, HealthData.DISTANCE, HealthData.CALORIES,
      HealthData.ACTIVE_DURATION);
  private static final Set<String> TYPES = Set.of(HealthData.HEART_RATE.name(), HealthData.LOCATION.name(),
      HealthData.STEPS.name(), HealthData.DISTANCE.name(), HealthData.CALORIES.name());

  private static final String NO_EXERCISE = "No exercise is in progress";

  /** Faster than this between two fixes, somebody put the device elsewhere (`location LAT LNG`): no distance covered. */
  private static final double MAX_SPEED = 100;

  /** What the app asked for, from an ExerciseConfig or a WarmUpConfig. */
  private static final class Config {
    byte[] message;
    int exercise;
    final Set<String> points = new LinkedHashSet<>();  // each new value
    final Set<String> aggregates = new LinkedHashSet<>();  // totals and statistics
    boolean autoPause, gps;
    final List<Goal> goals = new ArrayList<>();

    static Config exercise(byte[] message) {
      Config c = new Config();
      c.message = message;
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) {
        switch (r.field) {
          case 1 -> c.exercise = (int) r.number;
          case 2 -> c.points.add(HealthData.typeName(r.bytes));
          case 3 -> c.aggregates.add(HealthData.typeName(r.bytes));
          case 4 -> c.autoPause = r.number != 0;
          case 5 -> c.gps = r.number != 0;
          case 6 -> c.goals.add(new Goal(r.bytes));
          default -> {
          }
        }
      }
      return c;
    }

    static Config warmUp(byte[] message) {
      Config c = new Config();
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) {
        if (r.field == 1) c.exercise = (int) r.number;
        if (r.field == 2) c.points.add(HealthData.typeName(r.bytes));
      }
      c.gps = c.points.contains(HealthData.LOCATION.name());
      return c;
    }

    boolean wants(HealthData.Type t) {
      return points.contains(t.name()) || aggregates.contains(t.name());
    }

    /** Why Health Services refuses it, or null. */
    String refused() {
      if (!EXERCISES.containsKey(exercise)) return "Exercise type " + exercise + " is not supported on this device";
      if (autoPause) return "Auto-pause is not supported on this device";
      Set<String> types = new LinkedHashSet<>(points);
      types.addAll(aggregates);
      for (String t : types) if (!TYPES.contains(t)) return t + " is not supported on this device";
      for (Goal g : goals) if (!g.supported()) return "A goal for " + g.condition.type() + " is not supported on this device";
      if (gps) types.add(HealthData.LOCATION.name());
      return HealthServices.missing(types);
    }
  }

  /** An ExerciseGoal, and how often it was reached: once, or for a milestone at each further period. */
  private static final class Goal {
    private static final int MILESTONE = 2;

    final byte[] message;
    HealthData.Condition condition = new HealthData.Condition("", 0, 0);
    private int kind;
    private double period;
    private long reached;
    private Span span = new Span();  // since the exercise began, the goal was added or the last milestone
    private long activeBefore;  // the active time when the span began

    Goal(byte[] message) {
      this.message = message == null ? new byte[0] : message;
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) {
        switch (r.field) {
          case 1 -> kind = (int) r.number;
          case 2 -> condition = HealthData.Condition.read(r.bytes);
          case 3 -> period = HealthData.number(r.bytes);
          default -> {
          }
        }
      }
    }

    /** Its next milestone is measured from here on. */
    void begin(long active) {
      span = new Span();
      activeBefore = active;
    }

    boolean supported() {
      return GOALS.stream().anyMatch(t -> t.name().equals(condition.type()))
          && (condition.comparison() == HealthData.GREATER_THAN || condition.comparison() == HealthData.GREATER_THAN_OR_EQUAL);
    }

    boolean reachedNow(double value) {
      if (kind != MILESTONE || period <= 0) {
        if (reached > 0 || !condition.met(value)) return false;
        reached = 1;
        return true;
      }
      double periods = (value - condition.threshold()) / period;
      long times = (long) (condition.comparison() == HealthData.GREATER_THAN ? Math.ceil(periods) : Math.floor(periods) + 1);
      if (times <= reached) return false;
      reached = times;
      return true;
    }
  }

  /** What was measured over a span: the whole exercise, a lap, or up to a milestone. */
  private static final class Span {
    final long start = SimClock.currentTimeMillis();
    private final Map<String, Double> totals = new LinkedHashMap<>();
    private double min, max, sum;
    private int beats;

    void add(HealthData.Type type, double amount) {
      totals.merge(type.name(), amount, Double::sum);
    }

    double total(HealthData.Type type) {
      return totals.getOrDefault(type.name(), 0.0);
    }

    void heartRate(double bpm) {
      min = beats == 0 ? bpm : Math.min(min, bpm);
      max = beats == 0 ? bpm : Math.max(max, bpm);
      sum += bpm;
      beats++;
    }

    /** The AggregateDataPoints for the types asked for; an average heart rate needs a reading. */
    Map<HealthData.Type, Consumer<Proto.Writer>> aggregates(Set<String> wanted) {
      long now = Math.max(start, SimClock.currentTimeMillis());
      Map<HealthData.Type, Consumer<Proto.Writer>> out = new LinkedHashMap<>();
      for (HealthData.Type t : TOTALS) if (wanted.contains(t.name())) out.put(t, HealthData.total(t, total(t), start, now));
      if (beats > 0 && wanted.contains(HealthData.HEART_RATE.name())) {
        out.put(HealthData.HEART_RATE, HealthData.statistics(HealthData.HEART_RATE, min, max, sum / beats, start, now));
      }
      return out;
    }
  }

  // All guarded by this; what the client is told goes through the outbox.
  private int state = NONE;
  private int endReason;
  private Config config = new Config();
  private Span exercise = new Span(), lap = new Span();
  private int laps;
  private long activeBefore, activeSince;  // ms active until the last pause, and the uptime of the last start or resume
  private long lapActive;  // the active time when the lap began
  private final Map<String, Double> pending = new LinkedHashMap<>();  // the amounts no update has told yet
  private final List<Consumer<Proto.Writer>> achieved = new ArrayList<>();  // the goals no update has told yet
  private long told;  // when the last update with those went out, since boot
  private Location fix;
  private int gps = HealthData.LOCATION_ACQUIRING;  // the location's availability
  private Location from;  // where the distance was last measured from: the device's place at a start or resume, then each fix
  private boolean newFix;
  private IBinder listener;
  private boolean endUntold;  // it ended while nobody listened: the next listener hears of it
  private final Outbox outbox = new Outbox();

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Tick tick = new Tick();

  /** Once a second while the exercise is active, on the main looper; stopped, its queued run does nothing. */
  private final class Tick implements Sensors.Tick {
    @Override
    public void run() {
      synchronized (ExerciseService.this) {
        if (state != ACTIVE || !HealthServices.present()) return;
        handler.postDelayed(this, 1000);
        beat();
        tell(update());
      }
      outbox.send();
    }
  }

  ExerciseService() {
    super("IExerciseApiService");
  }

  @Override
  boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case GET_API_VERSION -> {
        reply.writeNoException();
        reply.writeInt(API_VERSION);
      }
      case GET_CAPABILITIES -> answer(reply, capabilities());
      case PREPARE -> {
        byte[] request = config(message(data));
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> prepare(Config.warmUp(request)));
      }
      case START -> {
        byte[] request = config(message(data));
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> start(Config.exercise(request)));
      }
      case PAUSE, RESUME, END, MARK_LAP -> {
        data.readString();  // the app's package
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> switch (code) {
          case PAUSE -> pause();
          case RESUME -> resume();
          case END -> end(USER_END);
          default -> markLap();
        });
      }
      case FLUSH -> {
        message(data);
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> started() ? told(update()) : refuse(NO_EXERCISE));
      }
      case GET_CURRENT_INFO -> {
        data.readString();
        IBinder callback = data.readStrongBinder();
        reply.writeNoException();
        event(callback, "internal.IExerciseInfoCallback", 1, info());
      }
      case SET_LISTENER -> {
        data.readString();
        IBinder callback = data.readStrongBinder(), status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> {
          listener = callback;
          if (endUntold) {
            endUntold = false;
            return told(update());
          }
          return state == PREPARING || started() ? told(availability(HealthData.HEART_RATE), availability(HealthData.LOCATION), update()) : told();
        });
      }
      case CLEAR_LISTENER -> {
        data.readString();
        IBinder callback = data.readStrongBinder(), status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> {
          if (listener == callback) listener = null;
          return told();
        });
      }
      case ADD_GOAL, REMOVE_GOAL -> {
        Goal goal = new Goal(goal(data));
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        act(status, () -> changeGoal(goal, code == ADD_GOAL));
      }
      case OVERRIDE_AUTO_PAUSE -> {
        message(data);
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        status(status, "Auto-pause is not supported on this device");
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /** What a call did: why it failed, or the events its listener hears after the call has succeeded. */
  private record Outcome(String error, List<byte[]> events) {}

  private static Outcome refuse(String error) {
    return new Outcome(error, List.of());
  }

  private static Outcome told(byte[]... events) {
    return new Outcome(null, List.of(events));
  }

  private void act(IBinder status, java.util.function.Supplier<Outcome> action) {
    Outcome o;
    boolean busy;
    synchronized (this) {
      o = action.get();
      busy = outbox.sending();
      Outcome done = o;
      if (!busy) outbox.add(() -> status(status, done.error()));  // before what the listener is told
      o.events().forEach(this::tell);
    }
    if (busy) status(status, o.error());  // the app may be waiting for it in the event it is hearing
    outbox.send();
    HealthServices.activityChanged();
  }

  /** With the lock held, and outbox.send() after it. */
  private void tell(byte[] event) {
    IBinder l = listener;
    if (l != null && event.length > 0) outbox.add(() -> event(l, "IExerciseUpdateListener", 1, event));
  }

  /** A request's package is field 1 and its configuration field 2. */
  private static byte[] config(byte[] request) {
    Proto.Reader r = new Proto.Reader(request);
    while (r.next()) if (r.field == 2) return r.bytes;
    return new byte[0];
  }

  /** An ExerciseGoalRequest is no message: the package, then the goal as writeParcelable writes it. */
  private static byte[] goal(Parcel data) {
    if (data.readInt() == 0) return null;
    data.readString();
    return data.readString() == null ? null : data.createByteArray();
  }

  private static byte[] capabilities() {
    return new Proto.Writer().message(1, all -> {
      for (int exercise : EXERCISES.keySet()) {
        all.message(1, entry -> entry.varint(1, exercise).message(2, c -> {
          c.message(1, HealthData.HEART_RATE::write).message(1, HealthData.LOCATION::write);
          for (HealthData.Type t : TOTALS) c.message(1, t::write);
          for (int field : new int[] {2, 3}) {  // goals, milestones
            for (HealthData.Type t : GOALS) {
              c.message(field, g -> g.message(1, t::write).varint(2, HealthData.GREATER_THAN)
                  .varint(2, HealthData.GREATER_THAN_OR_EQUAL));
            }
          }
          c.varint(4, 0).varint(5, 1);  // no auto-pause; laps
        }));
      }
    }).toBytes();
  }

  // ---- the exercise ----

  private boolean started() {
    return state == ACTIVE || state == PAUSED;
  }

  private Outcome prepare(Config c) {
    if (started()) return refuse("An exercise is already in progress");
    String refused = c.refused();
    if (refused != null) return refuse(refused);
    begin(c, PREPARING);
    return told(availability(HealthData.HEART_RATE), availability(HealthData.LOCATION), update());
  }

  private Outcome start(Config c) {
    String refused = c.refused();
    if (refused != null) return refuse(refused);
    byte[] superseded = started() ? ended(SUPERSEDED) : new byte[0];
    begin(c, ACTIVE);
    run();
    beat();
    return told(superseded, availability(HealthData.HEART_RATE), availability(HealthData.LOCATION), update());
  }

  private void begin(Config c, int now) {
    config = c;
    state = now;
    endReason = 0;
    exercise = new Span();
    lap = new Span();
    laps = 0;
    activeBefore = lapActive = 0;
    pending.clear();
    achieved.clear();
    c.goals.forEach(g -> g.begin(0));
    told = SystemClock.elapsedRealtime();
    newFix = fix != null;
    endUntold = false;
  }

  /** Active from now on. */
  private void run() {
    state = ACTIVE;
    activeSince = SystemClock.elapsedRealtime();
    from = fix;
    handler.removeCallbacks(tick);
    handler.postDelayed(tick, 1000);
  }

  /** The device is a watch again: an active exercise goes on being told. */
  synchronized void tickAgain() {
    from = null;  // the ground covered meanwhile does not count
    handler.removeCallbacks(tick);
    if (state == ACTIVE) handler.postDelayed(tick, 1000);
  }

  private void stop(int now) {
    if (state == ACTIVE) achieve();  // by the time that passed since the last update
    activeBefore = active();
    state = now;
    handler.removeCallbacks(tick);
  }

  private Outcome pause() {
    if (!started()) return refuse(NO_EXERCISE);
    if (state == PAUSED) return told();
    stop(PAUSED);
    return told(update());
  }

  private Outcome resume() {
    if (!started()) return refuse(NO_EXERCISE);
    if (state == ACTIVE) return told();
    run();
    return told(update());
  }

  /** The app's end, of a preparation too. */
  private Outcome end(int reason) {
    if (!started() && state != PREPARING) return refuse(NO_EXERCISE);
    return told(ended(reason));
  }

  private byte[] ended(int reason) {
    stop(ENDED);
    endReason = reason;
    endUntold = listener == null;
    return update();
  }

  private Outcome changeGoal(Goal goal, boolean add) {
    if (!started()) return refuse(NO_EXERCISE);
    if (!add) {
      config.goals.removeIf(g -> java.util.Arrays.equals(g.message, goal.message));
      return told();
    }
    if (!goal.supported()) return refuse("A goal for " + goal.condition.type() + " is not supported on this device");
    goal.begin(active());
    config.goals.add(goal);
    return told();
  }

  private Outcome markLap() {
    if (!started()) return refuse(NO_EXERCISE);
    laps++;
    long active = active(), now = SimClock.currentTimeMillis();
    Span done = lap;
    long inLap = active - lapActive;
    lap = new Span();
    lapActive = active;
    return told(new Proto.Writer().message(2, r -> r.message(1, s -> {
      s.varint(1, laps).varint(2, done.start).varint(3, Math.max(done.start, now)).varint(4, inLap);
      metrics(s, done);
    })).toBytes());
  }

  /** The totals and statistics in a lap's or a milestone's summary. */
  private void metrics(Proto.Writer summary, Span span) {
    span.aggregates(config.aggregates).forEach((type, point) -> summary.message(5, m -> m.message(1, type::write).message(2, point)));
  }

  /** Notes the goals reached by now for the next update a listener hears: a one-time goal, or a milestone's summary. */
  private void achieve() {
    for (Goal g : config.goals) {
      if (!g.reachedNow(value(g.condition.type()))) continue;
      if (g.kind != Goal.MILESTONE) {
        achieved.add(u -> u.message(5, a -> a.bytes(1, g.message)));
        continue;
      }
      long active = active();
      Proto.Writer s = new Proto.Writer().varint(1, g.span.start).varint(2, Math.max(g.span.start, SimClock.currentTimeMillis()))
          .varint(3, active - g.activeBefore).message(4, a -> a.bytes(1, g.message));
      metrics(s, g.span);
      achieved.add(u -> u.bytes(6, s.toBytes()));
      g.begin(active);
    }
  }

  /** Milliseconds active so far. */
  private long active() {
    return activeBefore + (state == ACTIVE ? SystemClock.elapsedRealtime() - activeSince : 0);
  }

  /** Counts the heart rate now towards the statistics: at each change and each second, so an average is over time. */
  private void beat() {
    float bpm = HealthServices.heartRate();
    if (Float.isNaN(bpm)) return;
    exercise.heartRate(bpm);
    lap.heartRate(bpm);
    for (Goal g : config.goals) g.span.heartRate(bpm);
  }

  private double value(String type) {
    if (type.equals(HealthData.ACTIVE_DURATION.name())) return active() / 1000;
    for (HealthData.Type t : TOTALS) if (t.name().equals(type)) return exercise.total(t);
    return 0;
  }

  // ---- what the device did ----

  void heartRateChanged(boolean availabilityMoved) {
    synchronized (this) {
      if (state != PREPARING && !started() || !config.wants(HealthData.HEART_RATE)) return;
      if (state == ACTIVE) beat();
      if (availabilityMoved) tell(availability(HealthData.HEART_RATE));
      tell(update());
    }
    outbox.send();
  }

  /** Steps, metres or calories: they count while the exercise is active. */
  void add(HealthData.Type type, double amount) {
    synchronized (this) {
      if (state != ACTIVE || !TOTALS.contains(type)) return;
      count(type, amount);
      tell(update());
    }
    outbox.send();
  }

  private void count(HealthData.Type type, double amount) {
    exercise.add(type, amount);
    lap.add(type, amount);
    for (Goal g : config.goals) g.span.add(type, amount);
    pending.merge(type.name(), amount, Double::sum);
  }

  /** A fix, or null while the device has no location, and the location's availability. */
  void located(Location l, int availability) {
    double covered = 0;
    synchronized (this) {
      boolean moved = gps != availability;
      gps = availability;
      fix = l;
      if (l == null) from = null;  // the ground covered meanwhile is not known
      if (state != PREPARING && !started() || !config.gps) return;
      if (moved) tell(availability(HealthData.LOCATION));
      if (l != null) {
        newFix = true;
        if (state == ACTIVE) {
          if (from != null) {
            double metres = from.distanceTo(l);
            double seconds = Math.max(1, (l.getElapsedRealtimeNanos() - from.getElapsedRealtimeNanos()) / 1e9);
            if (metres > 0 && metres <= MAX_SPEED * seconds) {
              covered = metres;
              count(HealthData.DISTANCE, metres);
            }
          }
          from = l;
        }
        tell(update());
      }
    }
    outbox.send();
    if (covered > 0) HealthServices.addToDay(HealthData.DISTANCE, covered);
  }

  // ---- events ----

  /** Whether a sensor has a reading, if the app asked for it; else an empty message. */
  private byte[] availability(HealthData.Type type) {
    if (type == HealthData.LOCATION) {
      return config.gps ? new Proto.Writer().message(3, HealthData.locationAvailability(gps)).toBytes() : new byte[0];
    }
    if (!config.wants(HealthData.HEART_RATE)) return new byte[0];
    int now = HealthServices.heartRateAvailability();
    return new Proto.Writer().message(3, HealthData.availability(HealthData.HEART_RATE, now)).toBytes();
  }

  /** The ExerciseUpdate event for now: the state, what is new since the last one, the totals and the goals just reached. */
  private byte[] update() {
    long now = SystemClock.elapsedRealtime(), active = active();
    Proto.Writer u = new Proto.Writer().varint(1, state);
    if (state != PREPARING) u.varint(2, exercise.start);
    u.varint(3, active);
    float bpm = HealthServices.heartRate();
    if (state != ENDED && !Float.isNaN(bpm)) point(u, HealthData.HEART_RATE, HealthData.heartRate(bpm));
    if (newFix && fix != null && state != ENDED) point(u, HealthData.LOCATION, HealthData.location(fix));
    long since = told;
    for (HealthData.Type t : TOTALS) {
      Double amount = pending.get(t.name());
      if (amount != null) point(u, t, HealthData.interval(t, amount, since, Math.max(since, now)));
    }
    if (state == ACTIVE) achieve();
    if (listener != null) achieved.forEach(goal -> goal.accept(u));
    if (config.message != null) u.bytes(7, config.message);
    if (state != PREPARING) exercise.aggregates(config.aggregates).values().forEach(a -> u.message(8, a));
    u.varint(9, now);
    if (state != PREPARING) u.message(10, c -> c.varint(1, SimClock.currentTimeMillis()).varint(2, active));
    if (endReason != 0) u.varint(11, endReason);
    if (listener != null) {  // else the next listener is told
      pending.clear();
      achieved.clear();
      newFix = false;
      told = now;
    }
    return new Proto.Writer().message(1, r -> r.bytes(1, u.toBytes())).toBytes();
  }

  private void point(Proto.Writer update, HealthData.Type type, Consumer<Proto.Writer> point) {
    if (config.points.contains(type.name())) update.message(4, m -> m.message(1, type::write).message(2, point));
  }

  private synchronized byte[] info() {
    return new Proto.Writer().bytes(1, info(state == PREPARING || started())).toBytes();
  }

  private byte[] info(boolean owned) {
    return new Proto.Writer().varint(1, owned ? OWNED_IN_PROGRESS : NONE_IN_PROGRESS).varint(2, owned ? config.exercise : 0).toBytes();
  }

  /** The ExerciseInfo of the exercise the wearer is doing, or null: preparing one is not doing it. */
  synchronized byte[] doing() {
    return started() ? info(true) : null;
  }

  /** The exercise for `whs`. */
  synchronized String describe() {
    String name = switch (state) {
      case PREPARING -> "preparing";
      case ACTIVE -> "active";
      case PAUSED -> "paused";
      case ENDED -> "ended";
      default -> "none";
    };
    if (state == NONE) return "exercise none";
    return String.format(Locale.ROOT, "exercise %s %s active=%ds steps=%d distance=%.1fm calories=%.1fkcal laps=%d",
        name, EXERCISES.get(config.exercise), active() / 1000, Math.round(exercise.total(HealthData.STEPS)),
        exercise.total(HealthData.DISTANCE), exercise.total(HealthData.CALORIES), laps);
  }

  /** Between tests. */
  synchronized void close() {
    state = NONE;
    listener = null;
    endUntold = false;
    fix = from = null;
    gps = HealthData.LOCATION_ACQUIRING;
    handler.removeCallbacks(tick);
  }
}
