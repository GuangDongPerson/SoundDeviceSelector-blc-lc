package com.daoke.snddev;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Both language tables, held at once, with a switch for which one {@link #t} reads.
 *
 * <p>Both instead of one because the language is not decided at load time any more: the plugin
 * attaches to a client that is already running and the player may change the game language without
 * restarting, so {@link #poll} re-reads it and the next chat line follows. Keeping the unused table
 * costs a few kilobytes and saves rebuilding the command, which is registered once and cannot be
 * re-registered with a different renderer.
 *
 * <p>Three levels per language exactly as the plugin spec asks for: jar {@code lang/<code>.properties}
 * is the source of truth, {@code <plugin>/config/lang/<code>.properties} overrides it, and
 * {@code BuiltinLang} — generated from those same files at build time — is the mirror used when the
 * bootstrap class loader refuses to serve a resource. Generating the mirror instead of hand-copying
 * it is deliberate: the spec's "three places, one string" rule has failed in this project before,
 * and a generated copy cannot drift.
 */
public final class Lang {
   private final Map<String, String> zh;
   private final Map<String, String> en;
   /**
    * Set by {@code -Dbt.sound.lang=…}: a diagnostic override that must not drift back when the game
    * language is read a moment later.
    */
   private final boolean pinned;
   private volatile boolean chinese;

   private Lang(Map<String, String> zh, Map<String, String> en, boolean chinese, boolean pinned) {
      this.zh = zh;
      this.en = en;
      this.chinese = chinese;
      this.pinned = pinned;
   }

   public static Lang load(Path pluginDir) {
      Map<String, String> en = builtin(BuiltinLang.EN);
      mergeJar(en, "en");
      mergeFile(en, pluginDir.resolve("config").resolve("lang").resolve("en.properties"));

      Map<String, String> zh = builtin(BuiltinLang.ZH);
      mergeJar(zh, "zh_CN");
      mergeFile(zh, pluginDir.resolve("config").resolve("lang").resolve("zh_CN.properties"));
      // A key missing from the Chinese file falls back to English rather than printing its own name.
      for (Map.Entry<String, String> e : en.entrySet()) {
         if (!zh.containsKey(e.getKey())) {
            zh.put(e.getKey(), e.getValue());
         }
      }

      String forced = System.getProperty("bt.sound.lang");
      if (forced != null && !forced.trim().isEmpty()) {
         return new Lang(zh, en, GameLanguage.isChinese(forced), true);
      }
      String code = GameLanguage.fromOptions(System.getProperty("user.dir"));
      if (code == null) {
         code = clientLanguage();
      }
      if (code == null) {
         code = Locale.getDefault().getLanguage();
      }
      Lang lang = new Lang(zh, en, GameLanguage.isChinese(code), false);
      PluginLog.info("chat language " + lang.code() + " (from "
            + (code == null ? "defaults" : code) + ")");
      return lang;
   }

   /**
    * Re-reads the game's language. Silent while nothing changed, which is every poll but one.
    *
    * <p>Called from the watcher every second and from every {@code /snd}, so the answer is never
    * older than the last command; the two reads behind it are cached fields, not a scan.
    */
   public void poll(Object client) {
      if (pinned) {
         return;
      }
      String code = GameLanguage.codeOf(client);
      if (code == null) {
         return;
      }
      boolean now = GameLanguage.isChinese(code);
      if (now != chinese) {
         chinese = now;
         PluginLog.info("game language is " + code + "; /snd now answers in " + code());
      }
   }

   /** Forces the table without pinning it: the override and the harness both use this. */
   public void useChinese(boolean value) {
      this.chinese = value;
   }

   /** {@code {0}} / {@code {1}} only — {@code String.format} would localise decimal separators. */
   public String t(String key, Object... args) {
      Map<String, String> table = chinese ? zh : en;
      String pattern = table.get(key);
      if (pattern == null) {
         pattern = en.get(key);
      }
      if (pattern == null) {
         return key;
      }
      String out = pattern;
      for (int i = 0; i < args.length; i++) {
         out = out.replace("{" + i + "}", args[i] == null ? "" : String.valueOf(args[i]));
      }
      return out;
   }

   public String code() {
      return chinese ? "zh_CN" : "en";
   }

   public boolean chinese() {
      return chinese;
   }

   private static Map<String, String> builtin(String[][] rows) {
      Map<String, String> map = new LinkedHashMap<String, String>();
      for (String[] row : rows) {
         map.put(row[0], row[1]);
      }
      return map;
   }

   private static void mergeJar(Map<String, String> into, String code) {
      InputStream in = Lang.class.getResourceAsStream("/lang/" + code + ".properties");
      if (in == null) {
         return;
      }
      try {
         load(into, new InputStreamReader(in, StandardCharsets.UTF_8));
      } catch (Throwable ignored) {
         // Built-in mirror already covers every key.
      } finally {
         close(in);
      }
   }

   private static void mergeFile(Map<String, String> into, Path file) {
      if (!Files.isRegularFile(file)) {
         return;
      }
      try {
         Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
         try {
            load(into, reader);
         } finally {
            reader.close();
         }
      } catch (Throwable ignored) {
         // A broken override must not blank the UI.
      }
   }

   private static void load(Map<String, String> into, Reader reader) throws Exception {
      Properties props = new Properties();
      props.load(reader);
      for (String name : props.stringPropertyNames()) {
         into.put(name, props.getProperty(name));
      }
   }

   private static void close(InputStream in) {
      try {
         in.close();
      } catch (Throwable ignored) {
      }
   }

   /**
    * The launcher's own language setting in {@code config/bridgetap.properties}.
    *
    * <p>The last fallback before the system locale, and only at attach time: it is the language of
    * the launcher window, not of the game, so it never overrides a live answer.
    */
   private static String clientLanguage() {
      try {
         Path file = java.nio.file.Paths.get(System.getProperty("user.dir", "."),
               "config", "bridgetap.properties");
         if (!Files.isRegularFile(file)) {
            return null;
         }
         Properties props = new Properties();
         Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
         try {
            props.load(reader);
         } finally {
            reader.close();
         }
         return props.getProperty("language");
      } catch (Throwable ignored) {
         return null;
      }
   }
}
