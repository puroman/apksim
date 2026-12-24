package dev.apksim.wear;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.Sensors;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MeasureClient's service: rapid readings while an app shows them. A watch measures the heart rate; it is ACQUIRING
 * while there is no reading, and each reading is a data point, the current one at registration and then each change.
 */
final class MeasureService extends HealthServices.Service {
  private static final int GET_API_VERSION = 1, REGISTER = 2, UNREGISTER = 3, GET_CAPABILITIES = 4;

  /** What a callback last heard; the reading is NaN while there is none. */
  private record Told(int availability, float bpm) {}

  /** Each callback with what it last heard, null for nothing yet; guarded by this. */
  private final Map<IBinder, Told> callbacks = new LinkedHashMap<>();
  private final Outbox outbox = new Outbox();

  MeasureService() {
    super("IMeasureApiService");
  }

  @Override
  boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case GET_API_VERSION -> {
        reply.writeNoException();
        reply.writeInt(1);
      }
      case GET_CAPABILITIES -> answer(reply, new Proto.Writer()
          .message(1, c -> c.message(1, HealthData.HEART_RATE::write)).toBytes());
      case REGISTER -> {
        String type = requested(message(data));
        IBinder callback = data.readStrongBinder(), status = data.readStrongBinder();
        String error = !type.equals(HealthData.HEART_RATE.name()) ? type + " cannot be measured on this device"
            : !Sensors.heartRatePermitted() ? HealthServices.missing(Sensors.heartRatePermission()) : null;
        reply.writeNoException();
        status(status, error);
        if (error == null) register(callback);
      }
      case UNREGISTER -> {
        String type = requested(message(data));
        IBinder callback = data.readStrongBinder(), status = data.readStrongBinder();
        if (type.equals(HealthData.HEART_RATE.name())) unregister(callback);
        reply.writeNoException();
        status(status, null);
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /** The data type a register or unregister request names. */
  private static String requested(byte[] request) {
    Proto.Reader r = new Proto.Reader(request);
    while (r.next()) if (r.field == 2) return HealthData.typeName(r.bytes);
    return "";
  }

  private void register(IBinder callback) {
    synchronized (this) {
      callbacks.put(callback, null);
    }
    heartRateChanged();
  }

  private synchronized void unregister(IBinder callback) {
    callbacks.remove(callback);
  }

  /** Tells each callback what it has not heard: whether there is a reading, and the reading. */
  void heartRateChanged() {
    synchronized (this) {
      Told now = new Told(HealthServices.heartRateAvailability(), HealthServices.heartRate());
      callbacks.replaceAll((callback, told) -> {
        if (told == null || told.availability != now.availability) availability(callback, now.availability);
        if (!Float.isNaN(now.bpm) && (told == null || told.bpm != now.bpm)) reading(callback, now.bpm);
        return now;
      });
    }
    outbox.send();
  }

  /** Between tests, and when the permission is gone: a measure callback has no event for that. */
  synchronized void close() {
    callbacks.clear();
  }

  private void reading(IBinder callback, float bpm) {
    send(callback, new Proto.Writer().message(1, points -> points.message(1, HealthData.heartRate(bpm))));
  }

  private void availability(IBinder callback, int availability) {
    send(callback, new Proto.Writer().message(2, HealthData.availability(HealthData.HEART_RATE, availability)));
  }

  private void send(IBinder callback, Proto.Writer event) {
    outbox.add(() -> event(callback, "IMeasureCallback", 1, event.toBytes()));
  }
}
