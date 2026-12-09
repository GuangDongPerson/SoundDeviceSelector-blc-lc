package com.daoke.snddev;

import com.bridger.compat.Log;

/**
 * Diagnostics, forwarded to {@code %LOCALAPPDATA%\BridgeTap\agent.log} through the core logger.
 *
 * <p>The spec puts plugin diagnostics in {@code agent.log} with the plugin id in front (§7.3) — that
 * file is what the launcher's log page tails, and it is the only place anyone looks when an
 * injection misbehaves. A private log file next to the plugin would just be a second place nobody
 * opens.
 *
 * <p>Every line stays on one line: {@code agent.log} is read as a stream by the log page and by
 * {@code Select-String}, and a stack trace would break that.
 *
 * <p>The id goes into the message rather than through {@code Log.info(tag, message)}: only the core
 * shipped with the current launcher has that overload, and the one installed here (agent jar 1.0.0)
 * does not — calling it would turn every log line into a {@code NoSuchMethodError} on the client that
 * matters most. The result reads {@code [bridgetap] [sound-device] ...}: the first tag is core's
 * default, ours is second and is what to grep for.
 */
public final class PluginLog {
   private static final String TAG = "[sound-device] ";
   /** Keys already warned about; a failure that repeats every poll must not become a log flood. */
   private static final java.util.Set<String> SEEN =
         java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

   private PluginLog() {
   }

   public static void info(String message) {
      Log.info(TAG + message);
   }

   public static void warn(String message) {
      Log.warn(TAG + message);
   }

   /**
    * Warns at most once per key.
    *
    * <p>For the catches that run inside the 250 ms loop: swallowing them entirely is what turns "the
    * scheduling call never worked" into "the feature never fires and the log is clean" (spec
    * §15.4.2), while logging every iteration buries the rest of the file.
    */
   public static void once(String key, String message) {
      if (SEEN.add(key)) {
         Log.warn(TAG + message);
      }
   }

   public static void error(String message, Throwable cause) {
      Log.warn(TAG + message + (cause == null ? "" : " | " + origin(cause)));
   }

   /** {@code java.lang.Foo: message @ Class.method(Foo.java:12)} — enough to find the line. */
   private static String origin(Throwable cause) {
      String text = cause.toString();
      StackTraceElement[] frames = cause.getStackTrace();
      if (frames.length > 0) {
         text = text + " @ " + frames[0].getClassName() + "." + frames[0].getMethodName()
               + "(" + frames[0].getFileName() + ":" + frames[0].getLineNumber() + ")";
      }
      return text;
   }
}
