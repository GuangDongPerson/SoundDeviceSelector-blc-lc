package com.daoke.snddev;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Properties;

/**
 * Remembers a selection made with {@code /snd} without touching launcher-owned config.properties.
 *
 * <p>v2.2 §12.3 makes a third-party plugin's config.properties read-only. The selection therefore
 * lives inside the plugin's own data/ directory. A fingerprint of the config snapshot makes a
 * launcher-side edit win: if config.properties changed since the command, the stale data/ selection
 * is discarded and the launcher value is used instead.
 */
public final class SelectionStore {
   private static final char[] HEX = "0123456789abcdef".toCharArray();

   private final Path file;

   public SelectionStore(Path file) {
      this.file = file;
   }

   public Path path() {
      return file;
   }

   /** Applies the remembered selection only when it belongs to this exact config snapshot. */
   public synchronized boolean restore(byte[] configBytes) {
      Properties props = load();
      if (props == null) {
         return false;
      }
      if (!fingerprint(configBytes).equals(props.getProperty("config"))) {
         PluginLog.info("command selection is older than config.properties; using launcher settings");
         clearInternal();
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
      return true;
   }

   /** Stores a command selection beside the config snapshot it was made against. */
   public synchronized void remember(String device, byte[] configBytes) {
      Properties props = new Properties();
      props.setProperty("config", fingerprint(configBytes));
      props.setProperty("device", device == null ? "" : device);

      ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
      try {
         Writer writer = new OutputStreamWriter(buffer, StandardCharsets.UTF_8);
         try {
            props.store(writer, "Sound Device Selector command selection");
         } finally {
            writer.close();
         }
         byte[] bytes = buffer.toByteArray();
         Files.createDirectories(file.getParent());
         Path temp = file.resolveSibling(file.getFileName() + ".tmp");
         Files.write(temp, bytes);
         try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                  StandardCopyOption.ATOMIC_MOVE);
         } catch (Throwable atomicFailed) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
         }
      } catch (Throwable t) {
         PluginLog.warn("selection state write failed: " + t);
      }
   }

   /** A launcher config change supersedes the last command selection. */
   public synchronized void clear() {
      clearInternal();
   }

   private void clearInternal() {
      try {
         Files.deleteIfExists(file);
      } catch (Throwable t) {
         PluginLog.once("selection-clear", "selection state delete failed: " + t);
      }
   }

   private Properties load() {
      if (!Files.isRegularFile(file)) {
         return null;
      }
      Properties props = new Properties();
      try {
         Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
         try {
            props.load(reader);
         } finally {
            reader.close();
         }
         return props;
      } catch (Throwable t) {
         PluginLog.warn("selection state read failed: " + t);
         return null;
      }
   }

   private static String fingerprint(byte[] bytes) {
      if (bytes == null) {
         return "absent";
      }
      try {
         byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
         StringBuilder out = new StringBuilder(digest.length * 2);
         for (byte value : digest) {
            int unsigned = value & 0xff;
            out.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0f]);
         }
         return out.toString();
      } catch (Throwable t) {
         return "length-" + bytes.length + "-" + java.util.Arrays.hashCode(bytes);
      }
   }
}
