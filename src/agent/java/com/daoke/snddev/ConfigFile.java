package com.daoke.snddev;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Properties;

/**
 * {@code <plugin>/config.properties}, read by content and never by timestamp.
 *
 * <p>Two processes touch this file: the launcher when the settings page edits a field, and this
 * plugin when a device is picked from chat. Value changes are therefore detected by comparing the
 * bytes, not the mtime — the launcher rewrites the whole file, and a same-millisecond rewrite with a
 * preserved timestamp is exactly the case that makes an mtime comparison stop detecting changes
 * forever (spec §15.3.1).
 *
 * <p>Every write goes through a sibling temp file and a rename, and the bytes that were written are
 * remembered as "already seen" (§15.3.3). Otherwise the next poll would read our own write as an
 * external edit, apply it, and keep the reconcile loop awake for nothing.
 *
 * <p>Values are sanitised of {@code =}, {@code :} and newlines before they reach disk (§15.3.5) —
 * both readers split a line on the first separator, so a device name carrying one would come back
 * truncated. Device names in the wild do contain parentheses, dots and dashes, but a colon is
 * possible, and a half-read name is worse than a name that no longer matches exactly: the library
 * compares names with separators and whitespace folded away, so a sanitised name still resolves.
 */
public final class ConfigFile {
   private final Path file;
   /** Bytes last applied, ours or theirs; {@code null} until something has been read. */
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

   /**
    * Marks bytes as already in effect, so a refresh does not treat our own write as a change.
    *
    * <p>It also applies them. The state a caller has just written is the state it wants, and going
    * through the same parser is what keeps "what is on disk" and "what is in memory" one value
    * instead of two that happen to agree — the mode this plugin had before, where a write updated
    * the file and left the in-memory copy to whoever wrote it.
    */
   public void acknowledge(byte[] bytes) {
      applied = bytes;
      if (bytes != null) {
         apply(bytes);
      }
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

   /**
    * Writes the two declared keys and leaves everything else alone (§15.3.4: the launcher keeps keys
    * it does not know about, so the plugin has to as well).
    *
    * @return the bytes that landed on disk, for {@link #acknowledge(byte[])}; {@code null} on failure
    */
   public static byte[] write(Path file, String device, boolean autoFollow) {
      Properties props = new Properties();
      byte[] existing = read(file);
      if (existing != null) {
         Properties loaded = parse(existing);
         if (loaded != null) {
            props = loaded;
         }
      }
      props.setProperty("device", sanitise(device));
      props.setProperty("autoFollow", String.valueOf(autoFollow));

      ByteArrayOutputStream buffer = new ByteArrayOutputStream(512);
      try {
         Writer writer = new OutputStreamWriter(buffer, StandardCharsets.UTF_8);
         try {
            props.store(writer, "Sound Device Selector");
         } finally {
            writer.close();
         }
         byte[] bytes = buffer.toByteArray();
         Path temp = file.resolveSibling(file.getFileName() + ".tmp");
         Files.createDirectories(file.getParent());
         Files.write(temp, bytes);
         try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                  StandardCopyOption.ATOMIC_MOVE);
         } catch (Throwable atomicFailed) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
         }
         return bytes;
      } catch (Throwable t) {
         PluginLog.warn("config write failed: " + t);
         return null;
      }
   }

   /** Replaces the characters both readers treat as a separator (§15.3.5). */
   public static String sanitise(String value) {
      if (value == null) {
         return "";
      }
      StringBuilder out = new StringBuilder(value.length());
      for (int i = 0; i < value.length(); i++) {
         char ch = value.charAt(i);
         out.append(ch == '=' || ch == ':' || ch == '\r' || ch == '\n' ? ' ' : ch);
      }
      return out.toString().trim();
   }
}
