package dev.apksim;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * A control command as the instance's log shows it. What is typed (passwords, pasted tokens) is told by its length only,
 * by whatever command it comes: `type`, or a `key` per character as UiAutomation's injectInputEvent and `adb shell input
 * keyevent` send it (issue 1129). So are the text of `clipboard set` and the token of an `auth` line (issue 1241).
 * scripts/drive.py and ctl.py print the same (`shown_command`).
 */
final class CommandLog {
  private CommandLog() {}

  static String shown(String[] a) {
    String all = String.join(" ", a);
    switch (a[0]) {
      case "checked" -> {
        // Control takes the word off; one that came another way (adb shell apksim) is refused, but logged first.
        return a.length > 1 ? "checked " + shown(Arrays.copyOfRange(a, 1, a.length)) : all;
      }
      case "type" -> {
        return "type (" + Math.max(0, all.length() - 5) + " characters)";
      }
      case "type64" -> {
        return "type64 (" + (a.length > 1 ? a[1].length() : 0) + " Base64 characters)";
      }
      case "key" -> {
        return a.length > 1 && types(a) ? "key (" + count(a) + " characters)" : all;
      }
      case "autofill" -> {
        return a.length > 2 && a[1].equals("fill") ? "autofill fill (" + a[2].length() + " characters)" : all;
      }
      case "devpush" -> {
        return a.length > 1 ? "devpush " + a[1] + " (" + (a.length > 2 ? a[2].length() : 0) + " characters)" : all;
      }
      case "clipboard" -> {
        // `clipboard set TEXT` copies all the words after `set`; `clipboard` alone reads, and has nothing to hide.
        return a.length > 2 && a[1].equals("set") ? "clipboard set (" + String.join(" ", Arrays.copyOfRange(a, 2, a.length)).length() + " characters)" : all;
      }
      case "auth" -> {
        // A token sent after a connection's first line (the first is read by Control.admit, which logs nothing).
        return a.length > 1 ? "auth (" + (all.length() - 5) + " characters)" : all;
      }
      case "system" -> {
        boolean extras = a.length > 2 && (a[1].equals("deliver") || a[1].equals("result") || a[1].equals("bind") || a[1].equals("broadcast"));
        if (!extras) return all;
        return String.join(" ", Arrays.copyOf(a, a.length - 1)) + " (" + a[a.length - 1].length() + " characters)";  // an intent's extras
      }
      default -> {
        return all;
      }
    }
  }

  /** Whether a `key` command types: with Ctrl or Meta it is a shortcut. The modifiers are left out of the log with the name. */
  private static boolean types(String[] a) {
    for (int i = 2; i < a.length; i++) if (a[i].equals("ctrl") || a[i].equals("meta")) return false;
    return character(a[1]) || typingKey(a[1].toUpperCase(Locale.ROOT));
  }

  /** A character by itself: some are a key's name (H), the others ("!", which the command refuses) are somebody's text too. */
  private static boolean character(String name) {
    return name.codePointCount(0, name.length()) == 1;
  }

  /** The reply to a `key` whose NAME no key has. The clients print it, so it does not repeat a character the line above hides. */
  static String unknownKey(String name) {
    return Answers.failed("unknown key: " + (character(name) ? "a character no key is named by (type TEXT types it)" : name));
  }

  /**
   * Whether the key NAME (KEYCODE_NAME) types something, or changes what the next one types (Shift, Alt: they tell a
   * capital from a small letter). The flight recorder leaves the same keys out of a recording when a password field has
   * the focus. By name, so that scripts/check-control-auth.sh can ask it without the framework.
   */
  static boolean typingKey(String name) {
    return name.length() == 1 || SYMBOLS.contains(name) || name.startsWith("NUMPAD_") && !name.equals("NUMPAD_ENTER");
  }

  private static final Set<String> SYMBOLS = Set.of("SPACE", "COMMA", "PERIOD", "GRAVE", "MINUS", "EQUALS", "LEFT_BRACKET",
      "RIGHT_BRACKET", "BACKSLASH", "SEMICOLON", "APOSTROPHE", "SLASH", "AT", "PLUS", "STAR", "POUND", "SHIFT_LEFT", "SHIFT_RIGHT",
      "ALT_LEFT", "ALT_RIGHT", "SYM", "EXPLORER", "ENVELOPE");

  private static String count(String[] a) {
    String n = "1";
    for (int i = 2; i < a.length; i++) if (a[i].matches("\\d+")) n = a[i];
    return n;
  }
}
