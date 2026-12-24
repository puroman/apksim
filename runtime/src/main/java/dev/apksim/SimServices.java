package dev.apksim;

import android.app.Application;
import android.app.GameManager;
import android.app.GameModeConfiguration;
import android.app.GameModeInfo;
import android.app.IGameManagerService;
import android.app.IUriGrantsManager;
import android.app.admin.DevicePolicyManager;
import android.app.people.ConversationStatus;
import android.app.people.IConversationListener;
import android.app.people.IPeopleManager;
import android.app.privatecompute.IMigrationRequestResultReceiver;
import android.app.privatecompute.IPccSandboxManager;
import android.app.privatecompute.MigrationException;
import android.app.sdksandbox.AppOwnedSdkSandboxInterface;
import android.app.sdksandbox.ILoadSdkCallback;
import android.app.sdksandbox.IRequestSurfacePackageCallback;
import android.app.sdksandbox.ISdkSandboxManager;
import android.app.sdksandbox.ISharedPreferencesSyncCallback;
import android.app.sdksandbox.LoadSdkException;
import android.app.sdksandbox.SandboxLatencyInfo;
import android.app.sdksandbox.SandboxedSdk;
import android.app.sdksandbox.SdkSandboxManager;
import android.app.sdksandbox.SharedPreferencesUpdate;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.pm.verify.domain.DomainOwner;
import android.content.pm.verify.domain.DomainSet;
import android.content.pm.verify.domain.DomainVerificationInfo;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.content.pm.verify.domain.IDomainVerificationManager;
import android.devicelock.IDeviceLockService;
import android.devicelock.IGetDeviceIdCallback;
import android.devicelock.IGetEnrollmentTypeCallback;
import android.devicelock.IGetKioskAppsCallback;
import android.devicelock.IIsDeviceLockedCallback;
import android.devicelock.IVoidResultCallback;
import android.hardware.lights.ColorSequence;
import android.hardware.lights.ILightsManager;
import android.hardware.lights.Light;
import android.hardware.lights.LightState;
import android.hardware.lights.MultiLightEffect;
import android.hardware.serial.ISerialManager;
import android.hardware.serial.SerialPortInfo;
import android.media.IMediaCommunicationService;
import android.media.MediaParceledListSlice;
import android.media.midi.IMidiDeviceOpenCallback;
import android.media.midi.IMidiManager;
import android.media.midi.MidiDeviceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.CpuUsageInfo;
import android.os.IBinder;
import android.os.IHardwarePropertiesManager;
import android.os.IInterface;
import android.os.ISecurityStateManager;
import android.os.PersistableBundle;
import android.os.Process;
import android.os.RemoteException;
import android.os.SecurityStateManager;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.os.storage.FileManager;
import android.os.storage.IFileService;
import android.os.storage.operations.FileOperationEnqueueResult;
import android.os.storage.operations.FileOperationRequest;
import android.os.storage.operations.FileOperationResult;
import android.os.storage.operations.sources.AppDataFileSource;
import android.util.ArrayMap;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.robolectric.RuntimeEnvironment;

/**
 * System services Robolectric publishes no binder for, so that getSystemService gave null where a device has the
 * service (docs/internals/robolectric-overrides.md "Services Robolectric lacks"). Each is made on its first lookup
 * ({@link LazyBinderServices#onMiss}) and answers what an API 37 emulator answers an ordinary app: nothing attached or
 * stored yet, SecurityException where the app lacks the permission, and the app's own state where it has some (people's
 * statuses, blobs). Its state lasts as long as the process, or the test.
 */
final class SimServices {
  private SimServices() {}

  private static final Map<String, IBinder> BINDERS = new HashMap<>();

  /** The service's binder, or null for one this device does not have. */
  static synchronized IBinder binder(String name) {
    IBinder b = BINDERS.get(name);
    if (b != null) return b;
    IInterface service;
    String descriptor;
    switch (name) {
      case "game" -> { service = new Game(); descriptor = IGameManagerService.Stub.DESCRIPTOR; }
      case "domain_verification" -> { service = new Domains(); descriptor = IDomainVerificationManager.Stub.DESCRIPTOR; }
      case "midi" -> {
        if (!app().getPackageManager().hasSystemFeature(PackageManager.FEATURE_MIDI)) return null;  // a TV, a watch
        service = new Midi();
        descriptor = IMidiManager.Stub.DESCRIPTOR;
      }
      case "people" -> { service = new People(); descriptor = IPeopleManager.Stub.DESCRIPTOR; }
      case "lights" -> { service = new Lights(); descriptor = ILightsManager.Stub.DESCRIPTOR; }
      case "hardware_properties" -> { service = new HardwareProperties(); descriptor = IHardwarePropertiesManager.Stub.DESCRIPTOR; }
      case "security_state" -> { service = new SecurityState(); descriptor = ISecurityStateManager.Stub.DESCRIPTOR; }
      case "serial" -> { service = new Serial(); descriptor = ISerialManager.Stub.DESCRIPTOR; }
      case "blob_store" -> { service = new SimBlobStore(); descriptor = android.app.blob.IBlobStoreManager.Stub.DESCRIPTOR; }
      case "sdk_sandbox" -> { service = new SdkSandbox(); descriptor = ISdkSandboxManager.Stub.DESCRIPTOR; }
      case "device_lock" -> { service = new DeviceLock(); descriptor = IDeviceLockService.Stub.DESCRIPTOR; }
      case "pcc_sandbox" -> { service = new PccSandbox(); descriptor = IPccSandboxManager.Stub.DESCRIPTOR; }
      case "file" -> { service = new FileOperations(); descriptor = IFileService.Stub.DESCRIPTOR; }
      case "uri_grants" -> { service = new UriGrants(); descriptor = IUriGrantsManager.Stub.DESCRIPTOR; }
      case "media_communication" -> { service = new MediaCommunication(); descriptor = IMediaCommunicationService.Stub.DESCRIPTOR; }
      default -> { return null; }
    }
    Binder made = new Binder();
    made.attachInterface(service, descriptor);
    BINDERS.put(name, made);
    return made;
  }

  /** Between tests: each service starts again, as on a fresh install. */
  static synchronized void reset() {
    BINDERS.clear();
    SimBlobStore.deleteFiles();
  }

  static Application app() {
    return RuntimeEnvironment.getApplication();
  }

  private static boolean holds(String permission) {
    return app().checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  private static void require(String permission, String message) {
    if (!holds(permission)) throw new SecurityException(message);
  }

  /** No game modes to choose from, as on a device whose user set none: standard for a game, unsupported for others. */
  private static final class Game extends IGameManagerService.Default {
    private static void manage() {
      require("android.permission.MANAGE_GAME_MODE", "Access denied to process: " + Process.myPid()
          + ", must have permission android.permission.MANAGE_GAME_MODE");
    }

    private static boolean isGame(String pkg) {
      try {
        return app().getPackageManager().getApplicationInfo(pkg, 0).category == ApplicationInfo.CATEGORY_GAME;
      } catch (PackageManager.NameNotFoundException e) {
        return false;
      }
    }

    @Override public int getGameMode(String pkg, int user) {
      boolean mine = pkg.equals(app().getPackageName()) || holds("android.permission.MANAGE_GAME_MODE");
      return mine && isGame(pkg) ? GameManager.GAME_MODE_STANDARD : GameManager.GAME_MODE_UNSUPPORTED;
    }

    @Override public int[] getAvailableGameModes(String pkg, int user) {
      manage();
      return isGame(pkg) ? new int[] {GameManager.GAME_MODE_STANDARD} : new int[0];
    }

    @Override public void setGameMode(String pkg, int mode, int user) { manage(); }
    @Override public GameModeInfo getGameModeInfo(String pkg, int user) { manage(); return null; }
    @Override public void updateCustomGameModeConfiguration(String pkg, GameModeConfiguration c, int user) { manage(); }
  }

  /** App Links: what a user's state is comes from {@link AppLinks}, which `pm set-app-links` writes. */
  private static final class Domains extends IDomainVerificationManager.Default {
    private static final String AGENT = "android.permission.DOMAIN_VERIFICATION_AGENT";
    private static final String SELECTION = "android.permission.UPDATE_DOMAIN_VERIFICATION_USER_SELECTION";

    private static void need(String permission) {
      require(permission, "Caller " + Process.myUid() + " does not hold " + permission);
    }

    @Override public DomainVerificationUserState getDomainVerificationUserState(String pkg, int user) {
      try {
        return AppLinks.userState(pkg, user);
      } catch (PackageManager.NameNotFoundException e) {
        throw new ServiceSpecificException(DomainVerificationManager.INTERNAL_ERROR_NAME_NOT_FOUND, pkg);
      }
    }

    @Override public List<String> queryValidVerificationPackageNames() { need(AGENT); return List.of(); }
    @Override public DomainVerificationInfo getDomainVerificationInfo(String pkg) { need(AGENT); return null; }
    @Override public List<DomainOwner> getOwnersForDomain(String domain, int user, boolean unverified) {
      need(SELECTION);
      return List.of();
    }
    @Override public int setDomainVerificationStatus(String id, DomainSet domains, int state) {
      need(AGENT);
      return DomainVerificationManager.ERROR_DOMAIN_SET_ID_INVALID;
    }
    @Override public void setDomainVerificationLinkHandlingAllowed(String pkg, boolean allowed, int user) { need(SELECTION); }
    @Override public int setDomainVerificationUserSelection(String id, DomainSet domains, boolean enabled, int user) {
      need(SELECTION);
      return DomainVerificationManager.ERROR_DOMAIN_SET_ID_INVALID;
    }
    @Override public void setUriRelativeFilterGroups(String pkg, Bundle groups) { need(AGENT); }
    @Override public Bundle getUriRelativeFilterGroups(String pkg, List<String> domains) { return new Bundle(); }
  }

  /** No MIDI device attached. An app's own MidiDeviceService is not listed as a virtual one. */
  private static final class Midi extends IMidiManager.Default {
    @Override public MidiDeviceInfo[] getDevices() { return new MidiDeviceInfo[0]; }
    @Override public MidiDeviceInfo[] getDevicesForTransport(int transport) { return new MidiDeviceInfo[0]; }
    @Override public void openDevice(IBinder client, MidiDeviceInfo device, IMidiDeviceOpenCallback callback) {
      throw new IllegalArgumentException("device does not exist: " + device);
    }
    @Override public void openBluetoothDevice(IBinder client, BluetoothDevice device, IMidiDeviceOpenCallback callback)
        throws RemoteException {
      callback.onDeviceOpened(null, null);  // not a MIDI peripheral
    }
  }

  /** The app's conversation statuses. A conversation is an enabled, long-lived shortcut, and goes with it. */
  private static final class People extends IPeopleManager.Default {
    private final Map<String, Map<String, ConversationStatus>> statuses = new HashMap<>();

    private Map<String, ConversationStatus> conversation(String pkg, String id) {
      List<ShortcutInfo> all = app().getSystemService(ShortcutManager.class).getShortcuts(ShortcutManager.FLAG_MATCH_DYNAMIC
          | ShortcutManager.FLAG_MATCH_PINNED | ShortcutManager.FLAG_MATCH_CACHED | ShortcutManager.FLAG_MATCH_MANIFEST);
      for (ShortcutInfo s : all) {
        if (s.getId().equals(id) && s.isLongLived() && s.isEnabled()) return statuses.computeIfAbsent(id, i -> new LinkedHashMap<>());
      }
      statuses.remove(id);
      throw new IllegalArgumentException(all.isEmpty() ? "No settings exist for package " + pkg : "Conversation does not exist");
    }

    @Override public synchronized void addOrUpdateStatus(String pkg, int user, String conversation, ConversationStatus status) {
      conversation(pkg, conversation).put(status.getId(), status);
    }
    @Override public synchronized void clearStatus(String pkg, int user, String conversation, String status) {
      conversation(pkg, conversation).remove(status);
    }
    @Override public synchronized void clearStatuses(String pkg, int user, String conversation) {
      conversation(pkg, conversation).clear();
    }
    @Override public synchronized ParceledListSlice getStatuses(String pkg, int user, String conversation) {
      Map<String, ConversationStatus> of = conversation(pkg, conversation);
      long now = System.currentTimeMillis();
      of.values().removeIf(s -> s.getEndTimeMillis() >= 0 && s.getEndTimeMillis() <= now);
      return new ParceledListSlice<>(new ArrayList<>(of.values()));
    }

    private static void read() {
      require("android.permission.READ_PEOPLE_DATA", "Caller doesn't have READ_PEOPLE_DATA permission.");
    }
    @Override public boolean isConversation(String pkg, int user, String id) {
      read();
      try {
        conversation(pkg, id);
        return true;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
    @Override public void registerConversationListener(String pkg, int user, String id, IConversationListener listener) { read(); }
  }

  /** No lights an app may set. */
  private static final class Lights extends ILightsManager.Default {
    private static void control() {
      require("android.permission.CONTROL_DEVICE_LIGHTS", "Access denied, requires: android.permission.CONTROL_DEVICE_LIGHTS");
    }
    @Override public List<Light> getLights() { control(); return List.of(); }
    @Override public LightState getLightState(int id) { control(); throw new IllegalArgumentException("Invalid light: " + id); }
    @Override public ColorSequence getLightSequence(int id) { control(); throw new IllegalArgumentException("Invalid light: " + id); }
    @Override public void openSession(IBinder token, int priority) { control(); }
    @Override public void closeSession(IBinder token) { control(); }
    @Override public void setLightStates(IBinder token, int[] ids, LightState[] states) { control(); }
    @Override public void setLightEffect(IBinder token, MultiLightEffect effect) { control(); }
  }

  /** Temperatures, fans and CPU times: for a device owner, and then no sensor to read. */
  private static final class HardwareProperties extends IHardwarePropertiesManager.Default {
    private static void allowed(String pkg) {
      if (holds("android.permission.DEVICE_POWER") || app().getSystemService(DevicePolicyManager.class).isDeviceOwnerApp(pkg)) return;
      throw new SecurityException(
          "The caller is neither a device owner, nor holding the DEVICE_POWER permission, nor the current VrListener.");
    }
    @Override public float[] getDeviceTemperatures(String pkg, int type, int source) { allowed(pkg); return new float[0]; }
    @Override public CpuUsageInfo[] getCpuUsages(String pkg) { allowed(pkg); return new CpuUsageInfo[0]; }
    @Override public float[] getFanSpeeds(String pkg) { allowed(pkg); return new float[0]; }
  }

  private static final class SecurityState extends ISecurityStateManager.Default {
    @Override public Bundle getGlobalSecurityState() {
      Bundle b = new Bundle();
      b.putString(SecurityStateManager.KEY_SYSTEM_SPL, Build.VERSION.SECURITY_PATCH);
      b.putString(SecurityStateManager.KEY_VENDOR_SPL, "");  // as a device without the vendor's property
      b.putString(SecurityStateManager.KEY_KERNEL_VERSION, AdbShell.KERNEL_VERSION);
      return b;
    }
  }

  private static final class Serial extends ISerialManager.Default {
    @Override public List<SerialPortInfo> getSerialPorts() { return List.of(); }
    @Override public String[] getSerialPortsInConfig() {
      require("android.permission.SERIAL_PORT", "Access denied, requires: android.permission.SERIAL_PORT");
      return new String[0];
    }
  }

  /** The SDK sandbox switched off, as it is on the API 37 emulator: no SDK loads, and the app's own interfaces are kept. */
  private static final class SdkSandbox extends ISdkSandboxManager.Default {
    private final Map<String, AppOwnedSdkSandboxInterface> own = new LinkedHashMap<>();

    @Override public void loadSdk(String pkg, IBinder caller, String sdk, SandboxLatencyInfo latency, Bundle params, ILoadSdkCallback callback)
        throws RemoteException {
      callback.onLoadSdkFailure(new LoadSdkException(SdkSandboxManager.LOAD_SDK_SDK_SANDBOX_DISABLED, "SDK sandbox is disabled"), latency);
    }
    @Override public void requestSurfacePackage(String pkg, String sdk, IBinder host, int display, int width, int height,
        SandboxLatencyInfo latency, Bundle params, IRequestSurfacePackageCallback callback) throws RemoteException {
      callback.onSurfacePackageError(SdkSandboxManager.REQUEST_SURFACE_PACKAGE_SDK_NOT_LOADED, "SDK is not loaded", latency);
    }
    @Override public synchronized void registerAppOwnedSdkSandboxInterface(String pkg, AppOwnedSdkSandboxInterface i, SandboxLatencyInfo l) {
      own.put(i.getName(), i);
    }
    @Override public synchronized void unregisterAppOwnedSdkSandboxInterface(String pkg, String name, SandboxLatencyInfo l) {
      own.remove(name);
    }
    @Override public synchronized List<AppOwnedSdkSandboxInterface> getAppOwnedSdkSandboxInterfaces(String pkg, SandboxLatencyInfo l) {
      return new ArrayList<>(own.values());
    }
    @Override public List<SandboxedSdk> getSandboxedSdks(String pkg, SandboxLatencyInfo l) { return new ArrayList<>(); }
    @Override public void syncDataFromClient(String pkg, SandboxLatencyInfo l, SharedPreferencesUpdate update,
        ISharedPreferencesSyncCallback callback) throws RemoteException {
      callback.onError(ISharedPreferencesSyncCallback.SANDBOX_NOT_AVAILABLE, "Sandbox not available");
    }
  }

  /** Financed devices' lock: for the lock's own app; this device has no kiosk app. */
  private static final class DeviceLock extends IDeviceLockService.Default {
    private static android.devicelock.ParcelableException refused() {
      return new android.devicelock.ParcelableException(new SecurityException());
    }
    @Override public void lockDevice(IVoidResultCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void unlockDevice(IVoidResultCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void clearDeviceRestrictions(IVoidResultCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void notifyKioskSetupFinished(IVoidResultCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void isDeviceLocked(IIsDeviceLockedCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void getDeviceId(IGetDeviceIdCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void getEnrollmentType(IGetEnrollmentTypeCallback c) throws RemoteException { c.onError(refused()); }
    @Override public void getKioskApps(IGetKioskAppsCallback c) throws RemoteException { c.onKioskAppsReceived(new ArrayMap<>()); }
  }

  /** Private Compute Core, for an app that is not one of its components. */
  private static final class PccSandbox extends IPccSandboxManager.Default {
    @Override public boolean isPccTrustedSystemComponent(int uid, String pkg) { return uid == Process.SYSTEM_UID; }
    @Override public void writeToAuditLog(PersistableBundle data, String pkg) {}
    @Override public void startNonPccProcessForDataMigration(IMigrationRequestResultReceiver r) throws RemoteException {
      r.onError(MigrationException.ERROR_INVOCATION_FAILED, "No data migration service found for calling package.");
    }
  }

  /**
   * FileManager's operations, whose only target is the app's Private Compute Core storage: an app without one gets its
   * request queued and then failed.
   */
  private static final class FileOperations extends IFileService.Default {
    private final Map<String, FileOperationResult> results = new HashMap<>();

    @Override public synchronized FileOperationEnqueueResult enqueueOperation(FileOperationRequest request, String pkg) {
      File source = request.getSource() instanceof AppDataFileSource s ? s.getFile() : null;
      if (source == null || !source.isAbsolute() || !source.toPath().normalize().startsWith(app().getDataDir().toPath())) {
        return new FileOperationEnqueueResult(FileOperationResult.ERROR_UNSUPPORTED_SOURCE);
      }
      String id = UUID.randomUUID().toString();
      results.put(id, new FileOperationResult.Builder(id, request).setStatus(FileOperationResult.STATUS_FAILED)
          .setErrorCode(FileOperationResult.ERROR_INVALID_REQUEST)
          .setErrorMessage("Package " + pkg + " does not have a valid PCC uid").build());
      return new FileOperationEnqueueResult(id);
    }
    @Override public synchronized FileOperationResult fetchResult(String id) { return results.get(id); }
    @Override public void registerCompletionListener(String id, String pkg) {
      FileOperationResult result = fetchResult(id);
      if (result == null) return;
      app().sendBroadcast(new Intent(FileManager.ACTION_FILE_OPERATION_COMPLETED).setPackage(pkg)
          .putExtra(FileManager.EXTRA_REQUEST_ID, id).putExtra(FileManager.EXTRA_RESULT, result));
    }
  }

  /** The grants the app gave: none another app has kept. Those it was given are ContentResolver's shadow's. */
  private static final class UriGrants extends IUriGrantsManager.Default {
    @Override public ParceledListSlice getUriPermissions(String pkg, boolean incoming, boolean persistedOnly) {
      return new ParceledListSlice<>(new ArrayList<>());  // the app's to change, as one that came in a parcel is
    }
    @Override public ParceledListSlice getGrantedUriPermissions(String pkg, int user) {
      require("android.permission.GET_APP_GRANTED_URI_PERMISSIONS",
          "Permission Denial: getGrantedUriPermissions() requires android.permission.GET_APP_GRANTED_URI_PERMISSIONS");
      return ParceledListSlice.emptyList();
    }
  }

  /** The platform's MediaSession2 (deprecated): the app's own sessions are not listed. */
  private static final class MediaCommunication extends IMediaCommunicationService.Default {
    @Override public MediaParceledListSlice getSession2Tokens(int user) { return MediaParceledListSlice.emptyList(); }
  }
}
