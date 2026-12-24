package dev.apksim.wear;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.SimClock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.robolectric.RuntimeEnvironment;

/**
 * PassiveMonitoringClient's service: what the wearer does while no exercise needs following, told to a callback, to a
 * PassiveListenerService of the app that is bound when there is something to tell, or to both. Each has its own config.
 */
final class PassiveService extends HealthServices.Service {
  private static final int GET_API_VERSION = 1, GET_CAPABILITIES = 6, FLUSH = 7, REGISTER_SERVICE = 11, REGISTER_CALLBACK = 12,
      UNREGISTER_SERVICE = 13, UNREGISTER_CALLBACK = 14;

  /** HealthEvent.Type.FALL_DETECTED, the one the client has a name for. */
  private static final int FALL = 3;

  /** The client refuses to register with less. */
  private static final int API_VERSION = 4;

  /** Each amount since the last update, and its total since midnight. */
  private enum Amount {
    STEPS(HealthData.STEPS, HealthData.STEPS_DAILY),
    DISTANCE(HealthData.DISTANCE, HealthData.DISTANCE_DAILY),
    CALORIES(HealthData.CALORIES, HealthData.CALORIES_DAILY),
    FLOORS(HealthData.FLOORS, HealthData.FLOORS_DAILY);

    final HealthData.Type type, daily;

    Amount(HealthData.Type type, HealthData.Type daily) {
      this.type = type;
      this.daily = daily;
    }
  }

  /** A PassiveListenerConfig, and why it cannot be had, or null. */
  private static final class Config {
    final Set<String> types = new LinkedHashSet<>();
    final List<Goal> goals = new ArrayList<>();
    boolean activity, falls;
    private final Set<String> needed = new LinkedHashSet<>();  // the types whose permissions it takes
    String refused;

    Config(byte[] message) {
      Set<String> known = new LinkedHashSet<>();
      known.add(HealthData.HEART_RATE.name());
      for (Amount a : Amount.values()) {
        known.add(a.type.name());
        known.add(a.daily.name());
      }
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) {
        switch (r.field) {
          case 1 -> types.add(HealthData.typeName(r.bytes));
          case 2 -> activity = r.number != 0;
          case 3 -> goals.add(new Goal(r.bytes));
          case 4 -> events(r.bytes == null ? new long[] {r.number} : r.packed());
          default -> {
          }
        }
      }
      needed.addAll(types);
      if (activity) needed.add(HealthData.STEPS.name());  // the same permission
      for (Goal g : goals) {
        needed.add(g.condition.type());
        if (g.daily() == null) refused = "A goal for " + g.condition.type() + " is not supported on this device";
      }
      for (String t : types) if (!known.contains(t)) refused = t + " is not supported on this device";
      if (refused == null) refused = missing();
    }

    private void events(long[] types) {
      for (long t : types) {
        if (t == FALL) falls = true;
        else refused = "Health event " + t + " is not supported on this device";
      }
    }

    /** The failure for a permission the app does not have (now), or null. */
    String missing() {
      return HealthServices.missing(needed);
    }
  }

  /** A PassiveGoal: reached at most once a day. */
  private static final class Goal {
    final byte[] message;
    HealthData.Condition condition = new HealthData.Condition("", 0, 0);
    private LocalDate reached;

    Goal(byte[] message) {
      this.message = message;
      Proto.Reader r = new Proto.Reader(message);
      while (r.next()) if (r.field == 1) condition = HealthData.Condition.read(r.bytes);
    }

    Amount daily() {
      for (Amount a : Amount.values()) if (a.daily.name().equals(condition.type())) return a;
      return null;
    }

    boolean reachedNow(Today today) {
      LocalDate now = Today.date();
      if (now.equals(reached) || !condition.met(today.total(daily().type))) return false;
      reached = now;
      return true;
    }
  }

  /** One of the two registrations an app can have. */
  private abstract class Listener {
    final Config config;
    private long told = SystemClock.elapsedRealtime();

    Listener(Config config) {
      this.config = config;
    }

    abstract void send(byte[] event);

    void close() {}

    /** The last it hears. */
    void lost() {
      send(new Proto.Writer().message(4, e -> {}).toBytes());
    }

    /** At registration: what the wearer is doing, the heart rate if there is one, the day's totals that have begun, and goals already reached. */
    final void begin() {
      Proto.Writer points = new Proto.Writer();
      heartRate(points);
      for (Amount a : Amount.values()) if (today.total(a.type) > 0) daily(points, a);
      update(points);
      activity();
      goals();
    }

    final void activity() {
      if (!config.activity) return;
      HealthServices.Activity a = HealthServices.activity();
      send(new Proto.Writer().message(1, r -> r.message(1, u -> u.message(2, i -> {
        i.varint(1, a.state());
        if (a.exercise() != null) i.bytes(2, a.exercise());
        i.varint(3, a.since());
      }))).toBytes());
    }

    final void fell() {
      if (!config.falls) return;
      send(new Proto.Writer().message(3, r -> r.message(1, e -> e.varint(1, FALL).varint(2, SimClock.currentTimeMillis()))).toBytes());
    }

    final void heartRate() {
      Proto.Writer points = new Proto.Writer();
      heartRate(points);
      update(points);
    }

    final void did(Amount a, double amount) {
      Proto.Writer points = new Proto.Writer();
      long now = SystemClock.elapsedRealtime();
      if (config.types.contains(a.type.name())) points.message(1, HealthData.interval(a.type, amount, told, now));
      told = now;
      daily(points, a);
      update(points);
      goals();
    }

    private void heartRate(Proto.Writer points) {
      float bpm = HealthServices.heartRate();
      if (!Float.isNaN(bpm) && config.types.contains(HealthData.HEART_RATE.name())) points.message(1, HealthData.heartRate(bpm));
    }

    private void daily(Proto.Writer points, Amount a) {
      if (!config.types.contains(a.daily.name())) return;
      points.message(1, HealthData.interval(a.daily, today.total(a.type), Today.start(), SystemClock.elapsedRealtime()));
    }

    private void update(Proto.Writer points) {
      byte[] update = points.toBytes();
      if (update.length > 0) send(new Proto.Writer().message(1, r -> r.bytes(1, update)).toBytes());
    }

    private void goals() {
      for (Goal g : config.goals) {
        if (g.reachedNow(today)) send(new Proto.Writer().message(2, r -> r.bytes(1, g.message)).toBytes());
      }
    }
  }

  private final class Callback extends Listener {
    private final IBinder binder;

    Callback(Config config, IBinder binder) {
      super(config);
      this.binder = binder;
    }

    @Override
    void send(byte[] event) {
      outbox.add(() -> event(binder, "IPassiveListenerCallback", 1, event));
    }
  }

  /** The app's PassiveListenerService, bound at the first event and until the registration ends. */
  private final class Bound extends Listener implements ServiceConnection {
    private final Intent intent;
    private final Application app = RuntimeEnvironment.getApplication();
    private final List<byte[]> waiting = new ArrayList<>();
    private boolean bound, closed, last;
    private IBinder binder;

    Bound(Config config, ComponentName service) {
      super(config);
      intent = new Intent().setComponent(service);
    }

    @Override
    void send(byte[] event) {
      if (binder != null) deliver(event);
      else waiting.add(event);
      if (bound) return;
      bound = app.bindService(intent, this, Context.BIND_AUTO_CREATE);
      if (!bound) System.err.println("[apksim] health services: cannot bind " + intent.getComponent().flattenToShortString());
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
      synchronized (PassiveService.this) {
        if (closed) return;
        binder = service;
        waiting.forEach(this::deliver);
        waiting.clear();
        if (last) close();
      }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
      synchronized (PassiveService.this) {
        binder = null;
      }
    }

    @Override
    void lost() {
      super.lost();
      last = true;
      if (binder != null) close();
    }

    private void deliver(byte[] event) {
      IBinder to = binder;
      BINDER.execute(() -> event(to, "IPassiveListenerService", 2, event));
    }

    @Override
    void close() {
      closed = true;
      if (bound) app.unbindService(this);
    }
  }

  /** The library calls the app's PassiveListenerService on the thread the event came on, a binder thread on a device. */
  private static final Executor BINDER = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "apksim-whs-binder");
    t.setDaemon(true);
    return t;
  });

  private final Today today;
  // Guarded by this, as all the listeners hold is.
  private Listener callback, service;
  private final Outbox outbox = new Outbox();

  PassiveService(Today today) {
    super("IPassiveMonitoringApiService");
    this.today = today;
  }

  @Override
  boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case GET_API_VERSION -> {
        reply.writeNoException();
        reply.writeInt(API_VERSION);
      }
      case GET_CAPABILITIES -> answer(reply, new Proto.Writer().message(1, c -> {
        c.message(1, HealthData.HEART_RATE::write);
        for (Amount a : Amount.values()) c.message(1, a.type::write).message(1, a.daily::write).message(2, a.daily::write);
        c.varint(4, FALL);
        for (int state = HealthServices.Activity.EXERCISE; state <= HealthServices.Activity.ASLEEP; state++) c.varint(5, state);
      }).toBytes());
      case REGISTER_CALLBACK -> {
        Config config = new Config(field(message(data), 2));
        IBinder to = data.readStrongBinder(), status = data.readStrongBinder();
        reply.writeNoException();
        register(config, new Callback(config, to), status);
      }
      case REGISTER_SERVICE -> {
        byte[] request = message(data);
        Config config = new Config(field(request, 3));
        ComponentName name = new ComponentName(RuntimeEnvironment.getApplication(), new String(field(request, 2),
            java.nio.charset.StandardCharsets.UTF_8));
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        register(config, new Bound(config, name), status);
      }
      case UNREGISTER_CALLBACK, UNREGISTER_SERVICE -> {
        data.readString();  // the app's package
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        synchronized (this) {
          if (code == UNREGISTER_CALLBACK) callback = null;
          else closeService();
        }
        status(status, null);
      }
      case FLUSH -> {  // nothing waits: each event went out as it happened
        message(data);
        IBinder status = data.readStrongBinder();
        reply.writeNoException();
        status(status, null);
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private static byte[] field(byte[] message, int field) {
    Proto.Reader r = new Proto.Reader(message);
    while (r.next()) if (r.field == field) return r.bytes;
    return new byte[0];
  }

  /** The status first, then what the listener is told at once. */
  private void register(Config config, Listener listener, IBinder status) {
    boolean busy;
    synchronized (this) {
      busy = outbox.sending();
      if (!busy) outbox.add(() -> status(status, config.refused));
      if (config.refused == null) {
        if (listener instanceof Bound) {
          closeService();
          service = listener;
        } else {
          callback = listener;
        }
        listener.begin();
      }
    }
    if (busy) status(status, config.refused);  // the app may be waiting for it in the event it is hearing
    outbox.send();
  }

  void heartRateChanged() {
    synchronized (this) {
      for (Listener l : listeners()) l.heartRate();
    }
    outbox.send();
  }

  /** The day's total already has the amount. */
  void did(HealthData.Type type, double amount) {
    synchronized (this) {
      for (Amount a : Amount.values()) if (a.type == type) for (Listener l : listeners()) l.did(a, amount);
    }
    outbox.send();
  }

  void activityChanged() {
    synchronized (this) {
      for (Listener l : listeners()) l.activity();
    }
    outbox.send();
  }

  void fell() {
    synchronized (this) {
      for (Listener l : listeners()) l.fell();
    }
    outbox.send();
  }

  /** A registration that lacks a permission now hears so and is gone: the app registers again once it has it. */
  void permissionLost() {
    synchronized (this) {
      if (callback != null && callback.config.missing() != null) {
        callback.lost();
        callback = null;
      }
      if (service != null && service.config.missing() != null) {
        service.lost();
        service = null;
      }
    }
    outbox.send();
  }

  private List<Listener> listeners() {
    List<Listener> out = new ArrayList<>();
    if (callback != null) out.add(callback);
    if (service != null) out.add(service);
    return out;
  }

  private void closeService() {
    if (service != null) service.close();
    service = null;
  }

  /** Between tests, when the app that was bound is gone. */
  synchronized void close() {
    if (service instanceof Bound b) b.closed = true;
    callback = service = null;
  }
}
