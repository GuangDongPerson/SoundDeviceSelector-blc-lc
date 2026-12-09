package com.daoke.snddev;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The language the game is actually running in.
 *
 * <p>Not {@code Locale.getDefault()}: an English client on a Chinese Windows is an ordinary setup,
 * and the chat line has to agree with the rest of the interface. Not a class-name lookup either —
 * BLC ships 1.8.9 under its obfuscated names and Lunar remaps the same classes through its own
 * loader, so the only thing both agree on is shape: the client object holds a settings object, and
 * that object holds exactly one {@code String} shaped like {@code zh_CN}. Walking that shape works
 * on both clients without knowing a single obfuscated name.
 *
 * <p>The lookup is cached after the first success: the field references do not change when the
 * player switches language in the game, only the value does, so a poll costs two reflective reads.
 */
public final class GameLanguage {
   private static final Pattern CODE = Pattern.compile("^[A-Za-z]{2,3}(?:_[A-Za-z]{2,4})?$");

   /** The client field holding the settings object (Minecraft.gameSettings). */
   private static volatile Field settingsField;
   /** The settings field holding the language code (GameSettings.language). */
   private static volatile Field codeField;
   private static volatile Class<?> settingsType;

   private GameLanguage() {
   }

   /**
    * The code the game is running, or {@code null} when the client cannot be read yet.
    *
    * <p>Called from the watcher and from the command thread, so the discovery is guarded by the
    * volatile writes above: two threads may both miss the cache and both walk the fields, and the
    * loser simply overwrites the winner with the same answer.
    */
   public static String codeOf(Object client) {
      if (client == null) {
         return null;
      }
      String cached = readCached(client);
      if (cached != null) {
         return cached;
      }
      if (!discover(client)) {
         return null;
      }
      return readCached(client);
   }

   /** {@code zh_CN}, {@code zh_TW}, {@code zh}, {@code chinese} … all count. */
   public static boolean isChinese(String code) {
      if (code == null) {
         return false;
      }
      String value = code.trim().toLowerCase(Locale.ROOT).replace('-', '_');
      return value.startsWith("zh") || "cn".equals(value) || "chinese".equals(value);
   }

   /**
    * Accepts the shapes a client writes: {@code en_US}, {@code zh_CN}, a bare {@code en}. Rejects
    * paths, numbers and anything else a settings object happens to keep as a string.
    */
   public static String normalise(String raw) {
      if (raw == null) {
         return null;
      }
      String value = raw.trim();
      if (value.isEmpty() || !CODE.matcher(value).matches()) {
         return null;
      }
      return value;
   }

   /**
    * {@code options.txt} in the game directory, and one level up.
    *
    * <p>Only the first read at attach time uses this: the file is what the game was last told to
    * use, which is a better guess than the system locale but a worse one than the live field. Two
    * levels because a multi-instance launcher often runs the JVM from the version directory while
    * the file sits in the instance root.
    */
   public static String fromOptions(String workingDir) {
      if (workingDir == null || workingDir.isEmpty()) {
         return null;
      }
      Path dir = Paths.get(workingDir);
      for (int level = 0; level < 3 && dir != null; level++) {
         String code = langLine(dir.resolve("options.txt"));
         if (code != null) {
            return code;
         }
         dir = dir.getParent();
      }
      return null;
   }

   private static String langLine(Path file) {
      if (!Files.isRegularFile(file)) {
         return null;
      }
      try {
         java.io.BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
         try {
            String line;
            while ((line = reader.readLine()) != null) {
               if (line.startsWith("lang:")) {
                  return normalise(line.substring(5));
               }
            }
            return null;
         } finally {
            reader.close();
         }
      } catch (Throwable t) {
         return null;
      }
   }

   // ------------------------------------------------------------------ reflection

   private static String readCached(Object client) {
      Field holder = settingsField;
      Field code = codeField;
      Class<?> type = settingsType;
      if (holder == null || code == null || type == null) {
         return null;
      }
      if (!holder.getDeclaringClass().isInstance(client)) {
         return null;
      }
      Object settings = read(holder, client);
      if (settings == null || !type.isInstance(settings)) {
         return null;
      }
      Object value = read(code, settings);
      return value instanceof String ? normalise((String) value) : null;
   }

   private static boolean discover(Object client) {
      for (Field holder : instanceFields(client.getClass())) {
         Class<?> type = holder.getType();
         if (type == String.class || type.isPrimitive() || type.isArray() || type.isEnum()
               || type.getName().startsWith("java.")) {
            continue;
         }
         Object settings = read(holder, client);
         if (settings == null) {
            continue;
         }
         Field code = findCodeField(settings);
         if (code == null) {
            continue;
         }
         settingsField = holder;
         codeField = code;
         settingsType = settings.getClass();
         PluginLog.info("game language lives in " + type.getName() + "." + code.getName()
               + " = " + read(code, settings));
         return true;
      }
      return false;
   }

   /**
    * The one field of the settings object that holds a language code.
    *
    * <p>A dotted code wins over a bare one when both exist, because the settings object also keeps
    * short strings for other options and {@code zh_CN} is unmistakable.
    */
   private static Field findCodeField(Object settings) {
      Field bare = null;
      for (Field field : instanceFields(settings.getClass())) {
         if (field.getType() != String.class) {
            continue;
         }
         Object value = read(field, settings);
         if (!(value instanceof String)) {
            continue;
         }
         String code = normalise((String) value);
         if (code == null) {
            continue;
         }
         if (code.indexOf('_') >= 0) {
            return field;
         }
         if (bare == null) {
            bare = field;
         }
      }
      return bare;
   }

   private static List<Field> instanceFields(Class<?> type) {
      List<Field> out = new ArrayList<Field>();
      for (Class<?> current = type; current != null && current != Object.class;
            current = current.getSuperclass()) {
         if (current.getName().startsWith("java.")) {
            break;
         }
         for (Field field : current.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
               continue;
            }
            out.add(field);
         }
      }
      return out;
   }

   private static Object read(Field field, Object owner) {
      try {
         if (!field.isAccessible()) {
            field.setAccessible(true);
         }
         return field.get(owner);
      } catch (Throwable t) {
         return null;
      }
   }
}
