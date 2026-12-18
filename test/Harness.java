import com.daoke.snddev.ConfigFile;
import com.daoke.snddev.DefaultWatcher;
import com.daoke.snddev.DeviceBackend;
import com.daoke.snddev.DeviceState;
import com.daoke.snddev.GameLanguage;
import com.daoke.snddev.Lang;
import com.daoke.snddev.LibraryDefinition;
import com.daoke.snddev.PluginLog;
import com.daoke.snddev.PluginPaths;
import com.daoke.snddev.SelectionStore;
import com.daoke.snddev.SoundService;
import com.daoke.snddev.SoundDeviceCommand;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.lwjgl.openal.AL;

import paulscode.sound.SoundSystem;
import paulscode.sound.SoundSystemConfig;

/**
 * Offline verification for the two halves that can be tested without the game:
 * the chat command (fake backend) and DeviceLibrary (real paulscode + LWJGL).
 */
public final class Harness {
   private static int checks;

   public static void main(String[] args) throws Exception {
      int code = 0;
      try {
         commandTests();
         languageTests();
         watcherTests();
         loaderTests();
         layoutTests();
         configTests();
         selectionTests();
         audioTests();
         System.out.println("ALL PASS (" + checks + " checks)");
      } catch (Throwable failure) {
         code = 1;
         failure.printStackTrace(System.out);
      } finally {
         // paulscode keeps a non-daemon command thread; without this the JVM lingers after a failure.
         System.exit(code);
      }
   }

   // ------------------------------------------------------------------ command

   private static void commandTests() {
      FakeBackend backend = new FakeBackend();
      Lang lang = Lang.load(Paths.get("."));
      // The table follows the game now, and this test runs outside a game: pin it so the assertions
      // below read the Chinese text instead of whatever locale this machine happens to have.
      lang.useChinese(true);
      SoundDeviceCommand command = new SoundDeviceCommand(backend, lang);

      List<String> lines = run(command, new String[] {});
      check(backend.refreshCount == 1, "every command reads the settings file first");
      check(lines.get(0).contains("声音"), "list header");
      check(lines.get(1).contains("1.") && lines.get(1).contains("跟随系统"), "follow is entry 1");
      check(lines.get(1).contains("当前"), "follow marked current");
      check(lines.get(2).contains("2."), "first device is entry 2");

      backend.device = backend.devices[1];
      lines = run(command, new String[] {"2"});
      check(backend.device.equals(backend.devices[0]), "index 2 selects the first real device");
      check(lines.get(0).contains("已切换到"), "switch confirmation");

      lines = run(command, new String[] {"99"});
      check(lines.get(0).contains("没有第 99 个"), "index out of range message");
      check(backend.device.equals(backend.devices[0]), "range error leaves selection alone");

      lines = run(command, new String[] {"跟随系统"});
      check(backend.device == null, "localised follow label selects follow");
      lines = run(command, new String[] {"follow"});
      check(backend.device == null, "ascii follow selects follow");

      lines = run(command, new String[] {"Realtek"});
      check(backend.device != null && backend.device.contains("Realtek"), "partial name match");

      lines = run(command, new String[] {"不存在的设备"});
      check(lines.get(0).contains("没有名称匹配"), "unknown name message");

      lines = run(command, new String[] {"扬声器"});
      check(lines.get(0).contains("匹配到多个设备"), "ambiguous name message");

      backend.failNext = true;
      lines = run(command, new String[] {"2"});
      check(lines.get(0).contains("打不开"), "open failure message");
      check(!backend.failNext, "failure consumed");
      backend.device = null;

      backend.available = false;
      lines = run(command, new String[] {});
      check(lines.get(0).contains("尚未就绪"), "offline message");
      backend.available = true;

      System.out.println("command tests done");
   }


   // ------------------------------------------------------------------ game language

   /**
    * The language of the chat answer follows the game, not the JVM.
    *
    * <p>Both clients are obfuscated and use different loaders, so the plugin cannot look the
    * language up by name; it walks the shape {@code client.settings.language}. That walk is what
    * these two fakes stand in for.
    */
   private static void languageTests() {
      System.clearProperty("bt.sound.lang");

      FakeSettings settings = new FakeSettings();
      FakeClient client = new FakeClient(settings);

      check("en_US".equals(GameLanguage.codeOf(client)),
            "language is read out of the client object");
      check(GameLanguage.isChinese("zh_CN") && GameLanguage.isChinese("zh_TW")
            && GameLanguage.isChinese("chinese") && !GameLanguage.isChinese("en_US"),
            "chinese detection covers every spelling");
      check(GameLanguage.normalise("C:\\Users\\ASUS\\.minecraft") == null
            && GameLanguage.normalise("16") == null,
            "paths and numbers are not language codes");

      Lang lang = Lang.load(Paths.get("."));
      lang.useChinese(false);
      check("en".equals(lang.code()), "english table selected");
      check(lang.t("chat.header").contains("Available"), "english header");
      check(lang.t("chat.follow").equals("Follow system"), "english follow entry");

      settings.language = "zh_CN";
      lang.poll(client);
      check("zh_CN".equals(lang.code()), "poll moved the table to chinese");
      check(lang.t("chat.header").contains("可用设备"), "chinese header");
      check(lang.t("chat.follow").equals("跟随系统"), "chinese follow entry");

      settings.language = "en_GB";
      lang.poll(client);
      check("en".equals(lang.code()), "poll moved back to english");

      // An unreadable client must not make the answer flap between two languages.
      String before = lang.code();
      lang.poll(null);
      check(before.equals(lang.code()), "a null client leaves the language alone");
      lang.poll(new Object());
      check(before.equals(lang.code()), "a client without settings is ignored");

      // The pinned override wins over whatever the game says, which is what a diagnostic needs.
      System.setProperty("bt.sound.lang", "en");
      Lang pinned = Lang.load(Paths.get("."));
      pinned.poll(client);
      check("en".equals(pinned.code()), "bt.sound.lang pins the language");
      System.clearProperty("bt.sound.lang");

      System.out.println("language tests done");
   }

   public static final class FakeSettings {
      String language = "en_US";
      int renderDistance = 8;
   }

   public static final class FakeClient {
      final FakeSettings settings;
      String mcDataDir = "C:\\Users\\ASUS\\AppData\\Roaming\\.minecraft";

      FakeClient(FakeSettings settings) {
         this.settings = settings;
      }
   }

   // ------------------------------------------------------------------ default watcher

   /**
    * The confirmation rule, which is the part of "follow the system" that can be wrong in a way no
    * human notices until the audio does not move. Windows reports the default role by role, so a
    * single sample mid-move must not be acted on.
    */
   private static void watcherTests() {
      DefaultWatcher watcher = new DefaultWatcher();
      check(!watcher.feed("A"), "first sample only establishes the baseline");
      check("A".equals(watcher.accepted()), "baseline accepted");
      check(!watcher.feed("B"), "one differing sample is not a change");
      check("A".equals(watcher.accepted()), "still on the old value");
      check(watcher.feed("B"), "two agreeing samples confirm the change");
      check("B".equals(watcher.accepted()), "confirmed value becomes the baseline");
      check(!watcher.feed("B"), "no repeat switch for the same endpoint");
      check(!watcher.feed(null), "a null sample never confirms");

      check(!watcher.feed("C"), "candidate armed");
      check(!watcher.feed("B"), "returning to the baseline disarms the candidate");
      check(!watcher.feed("C"), "the same candidate has to be seen twice again");
      check(watcher.feed("C"), "and then it confirms");

      watcher.accept("D");
      check(!watcher.feed("D"), "accept() resets without a pending change");
      System.out.println("watcher tests done");
   }

   // ------------------------------------------------------------------ loader

   /**
    * Lunar's genesis loader in miniature: it answers for its own jars and never falls through to the
    * bootstrap loader.
    *
    * <p>This is the live bug, reproduced: on Lunar every switch failed with
    * {@code NoClassDefFoundError: com/daoke/snddev/DeviceState} while the device list, the default
    * endpoint and {@code /snd info} all worked — nothing on those paths touches the plugin's own
    * classes. The assertion that matters is the class <em>identity</em>: if the library gets its own
    * copy of {@code DeviceState}, every field it publishes is invisible to the plugin.
    */
   private static void loaderTests() throws Exception {
      ClassLoader opaque = new OpaqueLoader(Harness.class.getClassLoader());
      Class<?> library = new LibraryDefinition(opaque)
            .define("com.daoke.snddev.library.DeviceLibrary");
      check(library.getClassLoader().getParent() == opaque,
            "library is defined in a child of the game loader");
      check(paulscode.sound.libraries.LibraryLWJGLOpenAL.class.isAssignableFrom(library),
            "superclass resolves through the game loader behind an opaque parent");
      Class<?> state = Class.forName("com.daoke.snddev.DeviceState", false, library.getClassLoader());
      check(state == DeviceState.class, "plugin state is the agent's own class, not a second copy");

      boolean refused = false;
      try {
         Class.forName("no.such.Type", false, library.getClassLoader());
      } catch (ClassNotFoundException expected) {
         refused = true;
      }
      check(refused, "an unknown name still fails instead of resolving to something else");
      System.out.println("loader tests done");
   }

   private static final class OpaqueLoader extends ClassLoader {
      OpaqueLoader(ClassLoader game) {
         super(game);
      }

      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
         if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
               || name.startsWith("sun.") || name.startsWith("org.lwjgl.")
               || name.startsWith("paulscode.")) {
            return super.loadClass(name, resolve);
         }
         throw new ClassNotFoundException(name);
      }
   }

   // ------------------------------------------------------------------ config

   private static void layoutTests() throws Exception {
      Path expected = Paths.get(System.getenv("LOCALAPPDATA"), "Xelun", "plugin", "sound-device")
            .toAbsolutePath().normalize();
      check(PluginPaths.pluginDir().toAbsolutePath().normalize().equals(expected),
            "plugin root is derived from the stable Xelun plugin path");
      check(PluginPaths.selectionFile().equals(PluginPaths.dataDir().resolve("selection.properties")),
            "command selection is stored under data/");

      Path log = PluginPaths.pluginDir().resolve("logs").resolve("plugin.log");
      Files.deleteIfExists(log);
      PluginLog.info("log probe");
      check(Files.isRegularFile(log), "plugin log is written to logs/plugin.log");
      List<String> lines = Files.readAllLines(log, java.nio.charset.StandardCharsets.UTF_8);
      String last = lines.get(lines.size() - 1);
      check(last.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"
            + " \\[sound-device\\] INFO log probe$"),
            "plugin log has a UTC stamp and the descriptor id as owner");
      Path aggregate = Paths.get(System.getenv("LOCALAPPDATA"), "Xelun", "agent.log");
      List<String> mirrored = Files.readAllLines(aggregate, java.nio.charset.StandardCharsets.UTF_8);
      check(last.equals(mirrored.get(mirrored.size() - 1)),
            "the same line is mirrored to the aggregate agent.log");
      System.out.println("layout tests done");
   }

   private static void writeConfig(Path file, String device, boolean autoFollow) throws Exception {
      Properties props = new Properties();
      props.setProperty("device", device == null ? "" : device);
      props.setProperty("autoFollow", String.valueOf(autoFollow));
      writeProperties(file, props);
   }

   private static void writeProperties(Path file, Properties props) throws Exception {
      Files.createDirectories(file.getParent());
      java.io.Writer writer = Files.newBufferedWriter(file, java.nio.charset.StandardCharsets.UTF_8);
      try {
         props.store(writer, null);
      } finally {
         writer.close();
      }
   }

   private static void configTests() throws Exception {
      Path dir = Paths.get("test", "config");
      Path file = dir.resolve("config.properties");
      Files.deleteIfExists(file);
      Files.createDirectories(dir);

      // No file yet: the declared default is follow-the-system, and that is not an error.
      DeviceState.setDevice("sentinel");
      DeviceState.setAutoFollow(true);
      SoundService.loadConfig(file);
      check(DeviceState.device().equals("sentinel"), "missing file leaves the state alone");

      writeConfig(file, "扬声器 (Realtek(R) Audio)", false);
      SoundService.loadConfig(file);
      check("扬声器 (Realtek(R) Audio)".equals(DeviceState.device()), "launcher device is read");
      check(!DeviceState.autoFollow(), "launcher autoFollow is read");

      // An empty value is how follow-the-system is stored, so it must load back as null.
      writeConfig(file, null, true);
      SoundService.loadConfig(file);
      check(DeviceState.device() == null, "empty device loads as follow-system");
      check(DeviceState.autoFollow(), "autoFollow back on");

      // Unknown keys from another build are ignored rather than making the file unreadable.
      Properties extra = new Properties();
      extra.setProperty("device", "VG27AQL3A (NVIDIA High Definition Audio)");
      extra.setProperty("autoFollow", "true");
      extra.setProperty("fromNewerBuild", "keep-me");
      writeProperties(file, extra);
      SoundService.loadConfig(file);
      check(DeviceState.device().contains("VG27AQL3A"), "known keys still load beside unknown keys");

      // --- the watcher: content, not timestamp (spec 15.3.1 / 15.3.3) -----------------------------
      Path watched = dir.resolve("watched.properties");
      Files.deleteIfExists(watched);
      DeviceState.setDevice(null);
      DeviceState.setAutoFollow(true);
      ConfigFile config = new ConfigFile(watched);
      check(!config.refresh(), "a missing file is not a change on a fresh reader");

      writeConfig(watched, "扬声器 (Realtek(R) Audio)", true);
      byte[] snapshot = Files.readAllBytes(watched);
      check(config.refresh(), "a launcher write is seen");
      check("扬声器 (Realtek(R) Audio)".equals(DeviceState.device()), "the launcher device is applied");
      check(Arrays.equals(config.snapshot(), snapshot), "snapshot matches the current config bytes");
      check(!config.refresh(), "the same bytes are not a change a second time");

      writeConfig(watched, null, true);
      check(config.refresh(), "another launcher edit is seen");
      check(DeviceState.device() == null && DeviceState.autoFollow(), "empty device becomes follow-system");

      Files.delete(watched);
      check(config.refresh(), "a deleted file is a change");
      check(DeviceState.device() == null && DeviceState.autoFollow(), "deleted file means defaults");

      System.out.println("config tests done");
   }

   private static void selectionTests() throws Exception {
      Path file = Paths.get("test", "data", "selection.properties");
      Files.deleteIfExists(file);
      SelectionStore store = new SelectionStore(file);
      byte[] snapshot = "device=\nautoFollow=true\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

      DeviceState.setDevice("sentinel");
      check(!store.restore(snapshot), "no command selection leaves the launcher value alone");
      check("sentinel".equals(DeviceState.device()), "missing selection does not change state");

      store.remember("扬声器 (Realtek(R) Audio)", snapshot);
      check(Files.isRegularFile(file), "command selection is stored in data/");
      DeviceState.setDevice(null);
      check(store.restore(snapshot), "matching command selection is restored across restart");
      check("扬声器 (Realtek(R) Audio)".equals(DeviceState.device()), "restored device matches");

      byte[] changed = "device=Other\nautoFollow=true\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      DeviceState.setDevice("launcher value");
      check(!store.restore(changed), "a changed launcher config outranks the old command selection");
      check("launcher value".equals(DeviceState.device()), "launcher value is untouched");
      check(!Files.exists(file), "stale command selection is cleared");

      store.remember(null, changed);
      DeviceState.setDevice("sentinel");
      check(store.restore(changed) && DeviceState.device() == null,
            "an explicit follow-system selection is restored too");
      System.out.println("selection tests done");
   }

   private static List<String> run(SoundDeviceCommand command, String[] args) {
      final List<String> lines = new ArrayList<String>();
      command.handle("/snd", args, new com.bridger.compat.chat.ChatReply() {
         @Override
         public void line(String text) {
            lines.add(text);
         }
      });
      return lines;
   }

   private static final class FakeBackend implements DeviceBackend {
      final String[] devices = {
            "扬声器 (MCHOSE X9)",
            "扬声器 (Realtek(R) Audio)",
            "VG27AQL3A (NVIDIA High Definition Audio)"
      };
      String device;
      boolean available = true;
      boolean failNext;
      int refreshCount;

      @Override
      public void refresh() {
         refreshCount++;
      }

      @Override
      public String[] devices() {
         return available ? devices : null;
      }

      @Override
      public String current() {
         return device;
      }

      @Override
      public String systemDefault() {
         return devices[0];
      }

      @Override
      public boolean autoFollow() {
         return true;
      }

      @Override
      public boolean select(String deviceName, DeviceBackend.Observer observer) {
         if (failNext) {
            failNext = false;
            if (observer != null) {
               observer.settled(false, deviceName, deviceName);
            }
            return true;
         }
         device = deviceName;
         if (observer != null) {
            observer.settled(true, deviceName, null);
         }
         return true;
      }

      @Override
      public boolean busy() {
         return false;
      }

      @Override
      public String failure() {
         return failNext ? null : "扬声器 (MCHOSE X9)";
      }
   }

   // ------------------------------------------------------------------ audio

   private static void audioTests() throws Exception {
      // Load DeviceLibrary from the bytes the build compiled in, not from build/lib-classes: that is
      // what the client does, and it is the only thing that exercises the octal-escaped literal in
      // DeviceLibraryBytes. A jar resource cannot be used at all (bootstrap cannot read one).
      byte[] embedded = embeddedLibraryBytes();
      File root = new File("test/embedded");
      byte[] compiled = Files.readAllBytes(
            new File("build/lib-classes/com/daoke/snddev/library/DeviceLibrary.class").toPath());
      check(Arrays.equals(embedded, compiled), "embedded library bytes match the compiled class");
      check(embeddedClassCount() > 1, "nested library classes are carried too");

      URLClassLoader game = new URLClassLoader(new URL[] {root.toURI().toURL()},
            Harness.class.getClassLoader());
      Class<?> library = Class.forName("com.daoke.snddev.library.DeviceLibrary", true, game);
      check(paulscode.sound.libraries.LibraryLWJGLOpenAL.class.isAssignableFrom(library),
            "embedded library links against paulscode");

      @SuppressWarnings("unchecked")
      List<Class<?>> libraries = (List<Class<?>>) (List<?>) SoundSystemConfig.getLibraries();
      if (libraries == null) {
         java.lang.reflect.Field field = SoundSystemConfig.class.getDeclaredField("libraries");
         field.setAccessible(true);
         libraries = new java.util.LinkedList<Class<?>>();
         field.set(null, libraries);
      }
      libraries.remove(library);
      libraries.add(0, library);

      // The client only registers CodecJOrbis ("ogg"); it has no WAV codec because every vanilla
      // sound ships as .ogg. The harness plays a WAV because generating one needs no encoder, so
      // it registers the codec the client never would.
      SoundSystemConfig.setCodec("wav", paulscode.sound.codecs.CodecWav.class);

      // A live SoundSystem is what registers LWJGL's ALC stubs; the game always has one before the
      // player can type /snd, so the harness does the same instead of calling list() on a cold JVM.
      DeviceState.setDevice(null);
      SoundSystem boot = new SoundSystem();
      String[] names = (String[]) library.getMethod("list").invoke(null);
      check(names != null && names.length > 0, "device list is not empty");
      System.out.println("devices: " + Arrays.toString(names));

      URL wav = new File("test/tone.wav").toURI().toURL();

      String chinese = null;
      for (String name : names) {
         if (name.contains("扬声器")) {
            chinese = name;
            break;
         }
      }
      String target = chinese != null ? chinese : names[names.length - 1];
      String other = null;
      for (String name : names) {
         if (!name.equals(target)) {
            other = name;
            break;
         }
      }
      System.out.println("target device: " + target);
      boot.cleanup();

      DeviceState.setDevice(target);
      SoundSystem system = new SoundSystem();
      check(target.equals(DeviceState.opened()), "opened the requested device");
      check(play(system, wav), "audio pipeline plays on " + target);
      system.cleanup();
      check(!DeviceState.audioReady(), "cleanup marked audio down");

      DeviceState.setDevice(null);
      system = new SoundSystem();
      check(DeviceState.opened() == null, "follow-system opens the default");
      check(play(system, wav), "audio pipeline plays on the default");
      system.cleanup();

      if (other != null) {
         DeviceState.setDevice(other);
         SoundSystem switched = new SoundSystem();
         check(other.equals(DeviceState.opened()), "switch to a second device works");
         check(play(switched, wav), "audio pipeline plays on the second device");
         switched.cleanup();
      }

      DeviceState.setDevice(target);
      SoundSystem second = new SoundSystem();
      check(target.equals(DeviceState.opened()), "second instance reopens the device");
      second.cleanup();

      DeviceState.setDevice("不存在的设备 XYZ");
      SoundSystem missing = new SoundSystem();
      check(DeviceState.opened() == null, "missing device falls back to the default");
      check("不存在的设备 XYZ".equals(DeviceState.takeOpenError()), "missing device is reported");
      check(play(missing, wav), "fallback still plays");
      missing.cleanup();

      if (other != null) {
         hotSwitchTests(library, wav, target, other);
      }

      DeviceState.setDevice(null);
      System.out.println("audio tests done");
   }


   /**
    * The switch as the service performs it: prepare on a worker thread, then hand the running
    * {@code SoundSystem} a fresh library that adopts the prepared context.
    *
    * <p>Rebuilding the system is what used to stall the game — its constructor sleeps 200 ms
    * unconditionally and its cleanup polls for the command thread — so the production path never
    * constructs one. Reusing the library instance is not an option either: a library whose sources
    * and buffers belonged to a destroyed context fails the first play after the switch
    * (AL_INVALID_ENUM from ChannelLWJGLOpenAL), so each switch starts from a new instance.
    *
    * <p>The number asserted here is how long the calling thread is blocked, which is the stutter the
    * user reported.
    */
   private static void hotSwitchTests(Class<?> library, URL wav, String target, String other)
         throws Exception {
      DeviceState.setDevice(target);
      SoundSystem live = new SoundSystem();
      check(target.equals(DeviceState.opened()), "hot: baseline device is live");

      java.lang.reflect.Field soundLibrary = SoundSystem.class.getDeclaredField("soundLibrary");
      soundLibrary.setAccessible(true);
      check(library.isInstance(soundLibrary.get(live)), "hot: the system holds our library");

      int retiredBefore = retiredCount(library);

      long prepareStart = System.nanoTime();
      boolean prepared = ((Boolean) library.getMethod("prepare", String.class)
            .invoke(null, other)).booleanValue();
      long prepareMillis = (System.nanoTime() - prepareStart) / 1000000L;
      check(prepared, "hot: prepare opened the endpoint in " + prepareMillis + " ms");
      check(AL.isCreated(), "hot: the playing context survives prepare");
      check(target.equals(DeviceState.opened()), "hot: nothing has switched yet");

      long millis = apply(soundLibrary, live, library);
      check(other.equals(DeviceState.opened()), "hot: adopted the prepared device");
      check(millis < 25, "hot: the caller was blocked for " + millis + " ms");
      check(AL.isCreated(), "hot: OpenAL stayed created across the switch");
      check(play(live, wav), "hot: audio plays on the adopted device");

      for (int i = 0; i < 60 && retiredCount(library) == retiredBefore; i++) {
         Thread.sleep(50L);
      }
      check(retiredCount(library) > retiredBefore, "hot: the previous context was retired");

      // Follow-the-system is the same path with a null name.
      check(((Boolean) library.getMethod("prepare", String.class)
            .invoke(null, new Object[] {null})).booleanValue(), "hot: prepare for the system default");
      millis = apply(soundLibrary, live, library);
      check(DeviceState.opened() == null, "hot: adopted the system default");
      check(play(live, wav), "hot: audio plays on the system default");

      // And back again, so a second switch on the same system is covered.
      check(((Boolean) library.getMethod("prepare", String.class)
            .invoke(null, target)).booleanValue(), "hot: prepare to go back");
      millis = apply(soundLibrary, live, library);
      check(target.equals(DeviceState.opened()), "hot: switched back on the same system");
      check(millis < 25, "hot: the second switch cost the caller " + millis + " ms");
      check(play(live, wav), "hot: audio plays again on " + target);
      live.cleanup();
   }

   /** {@code library.cleanup()} then a fresh instance adopted the prepared context. */
   private static long apply(java.lang.reflect.Field soundLibrary, SoundSystem live, Class<?> library)
         throws Exception {
      long started = System.nanoTime();
      paulscode.sound.Library current = (paulscode.sound.Library) soundLibrary.get(live);
      current.cleanup();
      Object fresh = library.getDeclaredConstructor().newInstance();
      soundLibrary.set(live, fresh);
      fresh.getClass().getMethod("init").invoke(fresh);
      return (System.nanoTime() - started) / 1000000L;
   }

   private static int retiredCount(Class<?> library) throws Exception {
      return ((Integer) library.getMethod("retiredCount").invoke(null)).intValue();
   }


   /** {@code DeviceLibraryBytes} is package-private on purpose; the harness goes in reflectively. */
   private static byte[] embeddedLibraryBytes() throws Exception {
      Class<?> type = Class.forName("com.daoke.snddev.DeviceLibraryBytes");
      Method count = type.getDeclaredMethod("count");
      Method name = type.getDeclaredMethod("name", int.class);
      Method bytes = type.getDeclaredMethod("bytes", int.class);
      count.setAccessible(true);
      name.setAccessible(true);
      bytes.setAccessible(true);
      int total = ((Integer) count.invoke(null)).intValue();
      File root = new File("test/embedded");
      byte[] outer = null;
      for (int i = 0; i < total; i++) {
         String entry = (String) name.invoke(null, Integer.valueOf(i));
         byte[] data = (byte[]) bytes.invoke(null, Integer.valueOf(i));
         File target = new File(root, entry);
         target.getParentFile().mkdirs();
         Files.write(target.toPath(), data);
         if (entry.endsWith("/DeviceLibrary.class")) {
            outer = data;
         }
      }
      if (outer == null) {
         throw new IllegalStateException("DeviceLibrary.class is missing from the build");
      }
      return outer;
   }

   private static int embeddedClassCount() throws Exception {
      Class<?> type = Class.forName("com.daoke.snddev.DeviceLibraryBytes");
      Method count = type.getDeclaredMethod("count");
      count.setAccessible(true);
      return ((Integer) count.invoke(null)).intValue();
   }

   private static boolean play(SoundSystem system, URL wav) throws Exception {
      system.newSource(false, "probe", wav, "tone.wav", false, 0f, 0f, 0f,
            SoundSystemConfig.ATTENUATION_NONE, 0f);
      system.setVolume("probe", 0.02f);
      system.play("probe");
      for (int i = 0; i < 40; i++) {
         if (system.playing("probe")) {
            system.stop("probe");
            return true;
         }
         Thread.sleep(50);
      }
      return false;
   }

   private static void check(boolean condition, String label) {
      checks++;
      if (!condition) {
         throw new AssertionError("FAILED: " + label);
      }
      System.out.println("ok " + checks + " - " + label);
   }
}
