package com.daoke.snddev;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The folder this plugin is allowed to live in.
 *
 * <p>v2.2 §6.5 / §12.3 fixes this path: {@code %LOCALAPPDATA%\Xelun\plugin\<safeId>}. The identity
 * is the descriptor {@code id}, never the runtime jar's location: the injector copies every launch
 * into a new file under {@code inject\}, so that path cannot own persistent state.
 */
public final class PluginPaths {
   public static final String ID = "sound-device";

   private static volatile Path cached;

   private PluginPaths() {
   }

   public static Path pluginDir() {
      Path known = cached;
      if (known != null) {
         return known;
      }
      Path value = localAppData().resolve("Xelun").resolve("plugin").resolve(safeId(ID));
      cached = value;
      return value;
   }

   public static Path dataDir() {
      return pluginDir().resolve("data");
   }

   /** The settings file the launcher writes and this plugin only reads, per v2.2 §12.3. */
   public static Path configFile() {
      return pluginDir().resolve("config.properties");
   }

   /** Command selections live in data/, never in the launcher-owned config.properties. */
   public static Path selectionFile() {
      return dataDir().resolve("selection.properties");
   }

   /** Directory added to the game's class loader so {@code DeviceLibrary} can see paulscode/LWJGL. */
   public static Path libDir() {
      return dataDir().resolve("lib");
   }

   /** Optional per-user translation overrides, same layout the spec uses for {@code config/lang}. */
   public static Path langDir() {
      return pluginDir().resolve("config").resolve("lang");
   }

   private static Path localAppData() {
      String local = System.getenv("LOCALAPPDATA");
      if (local == null || local.trim().isEmpty()) {
         local = Paths.get(System.getProperty("user.home", "."), "AppData", "Local").toString();
      }
      return Paths.get(local);
   }

   private static String safeId(String value) {
      StringBuilder out = new StringBuilder(value.length());
      for (int i = 0; i < value.length(); i++) {
         char ch = value.charAt(i);
         if ("\\/:*?\"<>|".indexOf(ch) < 0 && !Character.isISOControl(ch)) {
            out.append(ch);
         }
      }
      return out.toString();
   }

   public static void ensure(Path dir) {
      try {
         Files.createDirectories(dir);
      } catch (Throwable t) {
         PluginLog.once("ensure", "cannot create " + dir + " (" + t + "); logging and state stay off");
      }
   }
}
