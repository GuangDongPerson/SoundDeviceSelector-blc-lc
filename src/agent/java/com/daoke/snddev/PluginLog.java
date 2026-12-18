package com.daoke.snddev;

import com.bridger.compat.Log;

/**
 * Diagnostics, written through the core logger with the descriptor id as the explicit owner.
 *
 * <p>v2.2 §7.1 / §7.2 puts ordinary plugin diagnostics in
 * {@code <pluginDir>\logs\plugin.log}, in one-line
 * {@code <UTC timestamp> [sound-device] <LEVEL> <message>} form. The current core owns that file
 * and mirrors the same line to {@code %LOCALAPPDATA%\Xelun\agent.log}.
 *
 * <p>The owner must be passed explicitly: the one-argument overload infers ownership from the
 * caller's package, which would name this plugin {@code snddev} instead of its descriptor id.
 */
public final class PluginLog {
   private static final String OWNER = PluginPaths.ID;
   /** Keys already warned about; a failure that repeats every poll must not become a log flood. */
   private static final java.util.Set<String> SEEN =
         java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

   private PluginLog() {
   }

   public static void info(String message) {
      Log.info(OWNER, message);
   }

   public static void warn(String message) {
      Log.warn(OWNER, message);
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
         Log.warn(OWNER, message);
      }
   }

   public static void error(String message, Throwable cause) {
      Log.warn(OWNER, message + (cause == null ? "" : " | " + origin(cause)));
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
