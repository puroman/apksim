package dev.apksim;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.os.UserHandle;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.IndentingPrintWriter;
import android.util.PackageUtils;
import android.util.Patterns;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;

/**
 * App Links: each package's web hosts, what `pm set-app-links` and its siblings recorded for them, and what
 * DomainVerificationManager answers from that. apksim verifies no assetlinks.json, so nothing is verified until a command
 * says so. The commands, their output and their errors are AOSP's DomainVerificationShell and DomainVerificationDebug.
 * As a device's package manager state, what was set outlives a test; unlike a device's, it ends with the process.
 */
final class AppLinks {
  private AppLinks() {}

  // DomainVerificationState's codes, those the shell can set.
  private static final int NONE = 0, VERIFIED = 1, APPROVED = 2, DENIED = 3;

  private static final Pattern HOST = Pattern.compile("(\\*\\.)?" + Patterns.DOMAIN_NAME.pattern());

  /** Package, then host: the state set for it. */
  private static final Map<String, ArrayMap<String, Integer>> STATES = new HashMap<>();
  /** Package, then user: that user's choices. */
  private static final Map<String, Map<Integer, User>> USERS = new HashMap<>();

  private static final class User {
    final ArraySet<String> enabled = new ArraySet<>();
    boolean allowed = true;
  }

  /** A command's output and exit status. */
  record Result(String output, int status) {}

  private static final class Failed extends Exception {
    Failed(String message) {
      super(message);
    }
  }

  /** An uninstalled package takes what was set for it along. */
  static synchronized void forget(String pkg) {
    STATES.remove(pkg);
    USERS.remove(pkg);
  }

  // ---------------------------------------------------------------- what the framework is told

  static synchronized DomainVerificationUserState userState(String pkg, int user) throws PackageManager.NameNotFoundException {
    PackageInfo info = info(pkg);
    User chosen = USERS.getOrDefault(pkg, Map.of()).get(user);
    Map<String, Integer> states = STATES.getOrDefault(pkg, new ArrayMap<>());
    Map<String, Integer> hosts = new ArrayMap<>();
    for (String host : hosts(info, false, true)) {
      int state = states.getOrDefault(host, NONE);
      hosts.put(host, state == VERIFIED || state == APPROVED ? DomainVerificationUserState.DOMAIN_STATE_VERIFIED
          : chosen != null && chosen.enabled.contains(host) ? DomainVerificationUserState.DOMAIN_STATE_SELECTED
          : DomainVerificationUserState.DOMAIN_STATE_NONE);
    }
    return new DomainVerificationUserState(id(pkg), pkg, UserHandle.of(user), chosen == null || chosen.allowed, hosts);
  }

  private static UUID id(String pkg) {
    return UUID.nameUUIDFromBytes(pkg.getBytes(StandardCharsets.UTF_8));
  }

  private static PackageManager packageManager() {
    return RuntimeEnvironment.getApplication().getPackageManager();
  }

  private static PackageInfo info(String pkg) throws PackageManager.NameNotFoundException {
    return packageManager().getPackageInfo(pkg,
        PackageManager.GET_ACTIVITIES | PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.GET_SIGNING_CERTIFICATES);
  }

  /** The package's web link hosts, as DomainVerificationCollector picks them: all of them, or the autoVerify ones. */
  private static ArraySet<String> hosts(PackageInfo info, boolean autoVerify, boolean valid) {
    ArraySet<String> hosts = new ArraySet<>();
    if (info.activities == null) return hosts;
    for (ActivityInfo a : info.activities) {
      List<IntentFilter> filters;
      try {
        filters = Shadows.shadowOf(packageManager()).getIntentFiltersForActivity(new ComponentName(a.packageName, a.name));
      } catch (IllegalArgumentException e) {
        continue;  // one of another app's that apksim made without filters
      }
      for (IntentFilter f : filters) {
        boolean link = f.hasAction(Intent.ACTION_VIEW) && f.hasCategory(Intent.CATEGORY_BROWSABLE)
            && f.hasCategory(Intent.CATEGORY_DEFAULT) && (f.hasDataScheme("http") || f.hasDataScheme("https"));
        if (!link) continue;
        // Verification is only for a filter that asks for it and names no other scheme.
        if (autoVerify && (!f.getAutoVerify() || !webOnly(f))) continue;
        for (int i = 0; i < f.countDataAuthorities(); i++) {
          String host = f.getDataAuthority(i).getHost();
          if (HOST.matcher(host).matches() == valid) hosts.add(host);
        }
      }
    }
    return hosts;
  }

  private static boolean webOnly(IntentFilter f) {
    for (int i = 0; i < f.countDataSchemes(); i++) {
      if (!f.getDataScheme(i).equals("http") && !f.getDataScheme(i).equals("https")) return false;
    }
    return true;
  }

  // ---------------------------------------------------------------- pm's commands

  /** `pm set-app-links` and the rest; [a] starts with the command's name. */
  static synchronized Result command(List<String> a) {
    Args args = new Args(a);
    StringWriter out = new StringWriter();
    try {
      switch (a.get(0)) {
        case "get-app-links" -> get(args, out);
        case "set-app-links" -> set(args);
        case "set-app-links-user-selection" -> select(args);
        case "set-app-links-allowed" -> allow(args);
        default -> reset(args);
      }
      return new Result(out.toString(), 0);
    } catch (Failed e) {
      return new Result(e.getMessage() + "\n", 1);
    } catch (IllegalArgumentException | NullPointerException e) {
      // As a device's shell prints an uncaught exception, without its stack.
      return new Result("\nException occurred while executing '" + a.get(0) + "':\n" + e + "\n", 255);
    }
  }

  /** The arguments after a command's name, read as BasicShellCommandHandler reads them. */
  private static final class Args {
    private final List<String> all;
    private int at = 1;

    Args(List<String> all) {
      this.all = all;
    }

    /** The next option, or null at the first argument and after `--`. */
    String option() {
      if (at >= all.size() || !all.get(at).startsWith("-")) return null;
      String option = all.get(at++);
      return option.equals("--") ? null : option;
    }

    String next() {
      return at < all.size() ? all.get(at++) : null;
    }

    String required() {
      if (at >= all.size()) throw new IllegalArgumentException("Argument expected after \"" + all.get(at - 1) + "\"");
      return all.get(at++);
    }

    List<String> rest() {
      List<String> rest = all.subList(at, all.size());
      at = all.size();
      return rest;
    }
  }

  /** -1 is every user. This device has user 0, which "current" means. */
  private static int user(String arg) {
    if (arg.equals("all")) return -1;
    if (arg.equals("current") || arg.equals("cur")) return 0;
    try {
      return Integer.parseInt(arg);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Bad user number: " + arg);
    }
  }

  private static boolean enabled(String arg, String what) throws Failed {
    String s = arg.toLowerCase(Locale.US);
    if (s.equals("true") || s.equals("false")) return s.equals("true");
    throw new Failed("Error: invalid " + what + ": " + arg + " is not a valid boolean");
  }

  private static PackageInfo known(String pkg) throws Failed {
    try {
      return info(pkg);
    } catch (PackageManager.NameNotFoundException e) {
      throw new Failed("Package not found: " + pkg);
    }
  }

  private static List<String> installed() {
    return packageManager().getInstalledPackages(0).stream().map(p -> p.packageName).sorted().toList();
  }

  private static User userOf(String pkg, int user) {
    return USERS.computeIfAbsent(pkg, p -> new HashMap<>()).computeIfAbsent(Math.max(user, 0), u -> new User());
  }

  private static void set(Args args) throws Failed {
    String pkg = null;
    for (String o; (o = args.option()) != null;) {
      if (!o.equals("--package")) throw new Failed("Error: unknown option: " + o);
      pkg = args.required();
    }
    if (pkg == null || pkg.isEmpty()) throw new Failed("Error: no package specified");
    String code = args.required();
    int state = switch (code) {
      case "STATE_NO_RESPONSE", "0" -> NONE;
      case "STATE_SUCCESS", "1" -> VERIFIED;
      case "STATE_APPROVED", "2" -> APPROVED;
      case "STATE_DENIED", "3" -> DENIED;
      default -> throw new Failed("Invalid state option: " + code);
    };
    ArraySet<String> domains = new ArraySet<>(args.rest());
    if (domains.isEmpty()) throw new Failed("No domains specified");
    boolean every = domains.size() == 1 && domains.contains("all");
    boolean one = !pkg.equalsIgnoreCase("all");
    for (String p : one ? List.of(pkg) : installed()) {
      for (String host : hosts(known(p), true, true)) {
        if (!every && !domains.contains(host)) continue;
        Integer old = STATES.computeIfAbsent(p, k -> new ArrayMap<>()).put(host, state);
        // As on a device, a host one package just verified is taken from what a user had selected for others.
        boolean newly = (state == VERIFIED || state == APPROVED) && (old == null || old != VERIFIED && old != APPROVED);
        if (!one || !newly) continue;
        Map<Integer, User> owner = USERS.getOrDefault(p, Map.of());
        USERS.values().forEach(users -> users.forEach((id, u) -> {
          if (!owner.containsKey(id) || owner.get(id).allowed) u.enabled.remove(host);
        }));
      }
    }
  }

  private static void select(Args args) throws Failed {
    String pkg = null;
    Integer user = null;
    for (String o; (o = args.option()) != null;) {
      switch (o) {
        case "--user" -> user = user(args.required());
        case "--package" -> pkg = args.required();
        default -> throw new Failed("Error: unknown option: " + o);
      }
    }
    if (pkg == null || pkg.isEmpty()) throw new Failed("Error: no package specified");
    if (user == null) throw new Failed("Error: User ID not specified");
    String arg = args.next();
    if (arg == null) throw new Failed("Error: enabled param not specified");
    boolean enabled = enabled(arg, "enabled param");
    ArraySet<String> domains = new ArraySet<>(args.rest());
    if (domains.isEmpty()) throw new Failed("No domains specified");
    ArraySet<String> valid = hosts(known(pkg), false, true);
    if (domains.size() != 1 || !domains.contains("all")) valid.retainAll(domains);
    User mine = userOf(pkg, user);
    int id = Math.max(user, 0);
    // A host one package is selected for is no other's. As on a device, none is taken from any when one of the hosts
    // not yet selected here is verified for a package.
    if (valid.stream().noneMatch(host -> !mine.enabled.contains(host) && verified(host, id))) {
      for (Map<Integer, User> other : USERS.values()) {
        User u = other.get(id);
        if (u != null && u != mine) u.enabled.removeAll(valid);
      }
    }
    if (enabled) mine.enabled.addAll(valid);
    else mine.enabled.removeAll(valid);
  }

  /** Whether a package that may open links for [user] has [host] verified. */
  private static boolean verified(String host, int user) {
    return STATES.entrySet().stream().anyMatch(e -> {
      int state = e.getValue().getOrDefault(host, NONE);
      User u = USERS.getOrDefault(e.getKey(), Map.of()).get(user);
      return (state == VERIFIED || state == APPROVED) && (u == null || u.allowed);
    });
  }

  private static void allow(Args args) throws Failed {
    String pkg = null;
    Integer user = null;
    for (String o; (o = args.option()) != null;) {
      if (o.equals("--package")) pkg = args.next();
      else if (o.equals("--user")) user = user(args.required());
      else throw new Failed("Error: unexpected option: " + o);
    }
    if (pkg == null || pkg.isEmpty()) throw new Failed("Error: no package specified");
    if (user == null) throw new Failed("Error: user ID not specified");
    String arg = args.next();
    if (arg == null) throw new Failed("Error: allowed setting not specified");
    boolean allowed = enabled(arg, "allowed setting");
    for (String p : pkg.equalsIgnoreCase("all") ? installed() : List.of(pkg)) {
      known(p);
      userOf(p, user).allowed = allowed;
    }
  }

  private static void reset(Args args) throws Failed {
    Integer user = null;
    for (String o; (o = args.option()) != null;) {
      if (!o.equals("--user")) throw new Failed("Error: unknown option: " + o);
      user = user(args.required());
    }
    List<String> packages = args.rest();
    if (packages.isEmpty()) throw new Failed("Error: no package specified");
    if (packages.get(0).equalsIgnoreCase("all")) packages = installed();
    for (String p : packages) {
      if (user == null) {
        // Only what a verification agent may change goes: approved and denied stay, as on a device.
        if (STATES.containsKey(p)) STATES.get(p).values().removeIf(state -> state == VERIFIED);
        continue;
      }
      try {
        info(p);
      } catch (PackageManager.NameNotFoundException e) {
        throw new NullPointerException();  // what a device's command ends with here
      }
      if (user == -1) USERS.remove(p);
      else if (USERS.containsKey(p)) USERS.get(p).remove(user);
    }
  }

  private static void get(Args args, StringWriter out) throws Failed {
    Integer user = null;
    for (String o; (o = args.option()) != null;) {
      if (!o.equals("--user")) throw new Failed("Error: unknown option: " + o);
      user = user(args.required());
    }
    String pkg = args.next();
    IndentingPrintWriter writer = new IndentingPrintWriter(out, "  ", 120);
    writer.increaseIndent();
    for (String p : pkg != null ? List.of(pkg) : installed()) {
      PackageInfo info;
      try {
        info = info(p);
      } catch (PackageManager.NameNotFoundException e) {
        throw new Failed("Error: package " + p + " unavailable");
      }
      boolean header = printStates(writer, info);
      if (user != null) printSelection(writer, info, user, pkg != null || header);
    }
    writer.decreaseIndent();
    writer.flush();
  }

  private static boolean printStates(IndentingPrintWriter writer, PackageInfo info) {
    ArrayMap<String, Integer> states = new ArrayMap<>();
    states.putAll(STATES.getOrDefault(info.packageName, new ArrayMap<>()));
    for (String host : hosts(info, true, true)) states.putIfAbsent(host, NONE);
    if (states.isEmpty()) return false;
    Signature[] signatures = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    writer.println(info.packageName + ":");
    writer.increaseIndent();
    writer.println("ID: " + id(info.packageName));
    writer.println("Signatures: " + (signatures == null ? null
        : Arrays.toString(PackageUtils.computeSignaturesSha256Digests(signatures, ":"))));
    writer.decreaseIndent();
    writer.increaseIndent();
    ArraySet<String> invalid = hosts(info, true, false);
    if (!invalid.isEmpty()) {
      writer.println("Invalid autoVerify domains:");
      writer.increaseIndent();
      for (String host : invalid) writer.println(host);
      writer.decreaseIndent();
    }
    writer.println("Domain verification state:");
    writer.increaseIndent();
    for (int i = 0; i < states.size(); i++) {
      String state = switch (states.valueAt(i)) {
        case VERIFIED -> "verified";
        case APPROVED -> "approved";
        case DENIED -> "denied";
        default -> "none";
      };
      writer.println(states.keyAt(i) + ": " + state);
    }
    writer.decreaseIndent();
    writer.decreaseIndent();
    return true;
  }

  private static void printSelection(IndentingPrintWriter writer, PackageInfo info, int user, boolean header) {
    ArraySet<String> all = hosts(info, false, true);
    Map<Integer, User> users = USERS.getOrDefault(info.packageName, Map.of());
    List<Integer> ids = user != -1 ? List.of(user) : users.isEmpty() ? List.of(-1) : new ArrayList<>(users.keySet());
    for (int id : ids) {
      User chosen = users.get(id);
      ArraySet<String> enabled = chosen == null ? new ArraySet<>() : chosen.enabled;
      ArraySet<String> disabled = new ArraySet<>(all);
      disabled.removeAll(enabled);
      if (enabled.isEmpty() && disabled.isEmpty()) continue;
      if (!header) writer.println(info.packageName + " " + id(info.packageName) + ":");
      writer.increaseIndent();
      writer.println("User " + (id == -1 ? "all" : id) + ":");
      writer.increaseIndent();
      writer.println("Verification link handling allowed: " + (chosen == null || chosen.allowed));
      writer.println("Selection state:");
      writer.increaseIndent();
      printHosts(writer, "Enabled:", enabled);
      printHosts(writer, "Disabled:", disabled);
      writer.decreaseIndent();
      writer.decreaseIndent();
      writer.decreaseIndent();
    }
  }

  private static void printHosts(IndentingPrintWriter writer, String title, ArraySet<String> hosts) {
    if (hosts.isEmpty()) return;
    writer.println(title);
    writer.increaseIndent();
    for (String host : hosts) writer.println(host);
    writer.decreaseIndent();
  }
}
