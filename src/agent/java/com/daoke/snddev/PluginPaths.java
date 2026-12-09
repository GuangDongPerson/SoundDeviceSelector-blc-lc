package com.daoke.snddev;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Where this plugin is allowed to live.
 *
 * <p>The identity is the descriptor {@code id}, never the jar's own location: on the native path the
 * jar is a throw-away copy under {@code inject\}, and bootstrap-loaded classes have no
 * {@code ProtectionDomain} to ask (spec §15.2.1/§15.2.2).
 *
 * <p>The product root is <em>probed</em>, not assumed. It was renamed once already ({@code Xelun}
 * replaced {@code BridgeTap}) and both trees can sit on the same machine, because setting up a new
 * install does not delete the old one. When more than one tree holds this plugin's directory, the
 * live one is the one whose {@code agent.log} or {@code inject\} folder was touched most recently —
 * the injector rewrites {@code inject\} on every launch and the agent appends to {@code agent.log}
 * while it runs, so "most recently touched" is "the installation we are executing inside". Without
 * that tie-break, the plugin would read and write the abandoned tree's copy of
 * {@code config.properties} and the launcher's settings page would never agree with it.
 */
public final class PluginPaths {
   public static final String ID = "sound-device";

   /** Current product root first, then the pre-rename root. */
   private static final String[] ROOTS = {"Xelun", "BridgeTap"};

   private static volatile Path cached;

   private PluginPaths() {
   }

   public static Path pluginDir() {
      Path known = cached;
      if (known != null) {
         return known;
      }
      Path local = localAppData();
      Path first = null;
      Path best = null;
      long bestStamp = Long.MIN_VALUE;
      for (String root : ROOTS) {
         Path base = local.resolve(root);
         Path candidate = base.resolve("plugin").resolve(ID);
         if (first == null) {
            first = candidate;
         }
         if (!Files.isDirectory(candidate)) {
            continue;
         }
         long stamp = activity(base);
         if (best == null || stamp > bestStamp) {
            best = candidate;
            bestStamp = stamp;
         }
      }
      if (best != null) {
         if (!best.equals(first)) {
            PluginLog.info("using " + best + " (the other product root is not the live install)");
         }
         cached = best;
         return best;
      }
      // Nothing deployed yet: the current root is the right guess, and the caller creates it.
      cached = first;
      return first;
   }

   public static Path dataDir() {
      return pluginDir().resolve("data");
   }

   /**
    * The settings file the launcher owns, per spec §12.3: declared keys, defaults pre-filled, one
    * properties file in the plugin's own directory. The plugin writes it too — a device chosen from
    * chat has to survive a restart, and the launcher is not in the loop for that.
    */
   public static Path configFile() {
      return pluginDir().resolve("config.properties");
   }

   /** Directory added to the game's class loader so {@code DeviceLibrary} can see paulscode/LWJGL. */
   public static Path libDir() {
      return dataDir().resolve("lib");
   }

   /** Optional per-user translation overrides, same layout the spec uses for {@code config/lang}. */
   public static Path langDir() {
      return pluginDir().resolve("config").resolve("lang");
   }

   /** Newest of {@code <root>\agent.log} and {@code <root>\inject\}; {@code 0} when neither exists. */
   private static long activity(Path base) {
      long newest = 0L;
      newest = Math.max(newest, modified(base.resolve("agent.log")));
      newest = Math.max(newest, modified(base.resolve("inject")));
      newest = Math.max(newest, modified(base.resolve("launcher.log")));
      return newest;
   }

   private static long modified(Path path) {
      try {
         return Files.exists(path) ? Files.getLastModifiedTime(path).toMillis() : 0L;
      } catch (Throwable t) {
         return 0L;
      }
   }

   private static Path localAppData() {
      String local = System.getenv("LOCALAPPDATA");
      if (local == null || local.trim().isEmpty()) {
         local = Paths.get(System.getProperty("user.home", "."), "AppData", "Local").toString();
      }
      return Paths.get(local);
   }

   public static void ensure(Path dir) {
      try {
         Files.createDirectories(dir);
      } catch (Throwable t) {
         PluginLog.once("ensure", "cannot create " + dir + " (" + t + "); logging and state stay off");
      }
   }
}
