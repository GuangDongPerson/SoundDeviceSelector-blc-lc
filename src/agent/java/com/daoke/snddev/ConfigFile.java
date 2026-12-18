package com.daoke.snddev;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;

/**
 * {@code <plugin>/config.properties}, read by content and never by timestamp.
 *
 * <p>v2.2 §12.3 makes a third-party plugin's config launcher-owned and read-only: this class never
 * writes it. Value changes are therefore detected by comparing the bytes, not the mtime — the
 * launcher rewrites the whole file, and a same-millisecond rewrite with a preserved timestamp is
 * exactly the case that makes an mtime comparison stop detecting changes forever (§15.3.1).
 * Device choices made from chat live in {@link SelectionStore} under the plugin's own data/.
 */
public final class ConfigFile {
   private final Path file;
   /** Bytes last applied from the launcher-owned config; {@code null} until it has been read. */
   private byte[] applied;

   public ConfigFile(Path file) {
      this.file = file;
   }

   public Path path() {
      return file;
   }

   /**
    * Applies what is on disk when it differs from what was applied.
    *
    * @return true when the file changed and the state now reflects it; false when it was unchanged,
    *         missing, or unparsable (a broken file must not blank a working selection)
    */
   public boolean refresh() {
      byte[] data = read(file);
      if (data == null) {
         if (applied == null) {
            return false;
         }
         applied = null;
         DeviceState.setDevice(null);
         DeviceState.setAutoFollow(true);
         PluginLog.warn("config.properties disappeared; back to the defaults");
         return true;
      }
      if (applied != null && Arrays.equals(applied, data)) {
         return false;
      }
      if (!apply(data)) {
         return false;
      }
      applied = data;
      return true;
   }

   private boolean apply(byte[] data) {
      Properties props = parse(data);
      if (props == null) {
         return false;
      }
      String device = props.getProperty("device");
      if (device != null) {
         device = device.trim();
         if (device.isEmpty()) {
            device = null;
         }
      }
      DeviceState.setDevice(device);
      String auto = props.getProperty("autoFollow");
      if (auto != null) {
         DeviceState.setAutoFollow(!"false".equalsIgnoreCase(auto.trim()));
      }
      return true;
   }

   private static Properties parse(byte[] data) {
      Properties props = new Properties();
      try {
         Reader reader = new java.io.InputStreamReader(
               new java.io.ByteArrayInputStream(data), StandardCharsets.UTF_8);
         try {
            props.load(reader);
         } finally {
            reader.close();
         }
         return props;
      } catch (Throwable t) {
         PluginLog.warn("config.properties is not readable: " + t);
         return null;
      }
   }

   private static byte[] read(Path file) {
      try {
         return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
      } catch (Throwable t) {
         PluginLog.warn("config read failed: " + t);
         return null;
      }
   }

   /** Current config bytes, used only to tie a command selection to the config snapshot. */
   public byte[] snapshot() {
      return read(file);
   }
}
