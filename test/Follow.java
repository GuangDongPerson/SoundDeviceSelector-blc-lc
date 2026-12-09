import com.daoke.snddev.DefaultWatcher;
import com.daoke.snddev.DeviceState;
import com.daoke.snddev.library.DeviceLibrary;

import java.io.File;
import java.net.URL;
import java.util.Arrays;
import java.util.List;

import paulscode.sound.SoundSystem;
import paulscode.sound.SoundSystemConfig;

/**
 * Runs the plugin's "follow the system" loop against the real Windows default endpoint, without the
 * game: sample {@code DeviceLibrary.defaultDevice()}, confirm a change with {@link DefaultWatcher},
 * prepare a context, re-arm the library, play a tone. The audio side is identical to production; only
 * the chat command and the Minecraft binding are absent.
 *
 * <p>Driven by {@code test/follow_probe.py}, which flips the default endpoint while this runs.
 */
public final class Follow {
   public static void main(String[] args) throws Exception {
      System.out.println("cp = " + System.getProperty("java.class.path"));
      try {
         System.out.println("codec = " + Class.forName("paulscode.sound.codecs.CodecWav"));
      } catch (Throwable t) {
         System.out.println("codec missing: " + t);
      }
      @SuppressWarnings("unchecked")
      List<Class<?>> libraries = (List<Class<?>>) (List<?>) SoundSystemConfig.getLibraries();
      if (libraries == null) {
         java.lang.reflect.Field field = SoundSystemConfig.class.getDeclaredField("libraries");
         field.setAccessible(true);
         libraries = new java.util.LinkedList<Class<?>>();
         field.set(null, libraries);
      }
      libraries.remove(DeviceLibrary.class);
      libraries.add(0, DeviceLibrary.class);
      SoundSystemConfig.setCodec("wav", paulscode.sound.codecs.CodecWav.class);

      DeviceState.setDevice(null);
      SoundSystem system = new SoundSystem();
      java.lang.reflect.Field soundLibrary = SoundSystem.class.getDeclaredField("soundLibrary");
      soundLibrary.setAccessible(true);
      DeviceLibrary backend = (DeviceLibrary) soundLibrary.get(system);
      URL wav = new File("test/tone.wav").toURI().toURL();

      String[] names = DeviceLibrary.list();
      System.out.println("devices  = " + Arrays.toString(names));
      System.out.println("baseline = " + DeviceLibrary.defaultDevice()
            + "  (follow system, opened=" + DeviceState.opened() + ")");
      check(play(system, wav), "baseline audio plays");

      DefaultWatcher watcher = new DefaultWatcher();
      watcher.accept(DeviceLibrary.defaultDevice());

      long deadline = System.currentTimeMillis() + Long.parseLong(args[0]) * 1000L;
      int switched = 0;
      while (System.currentTimeMillis() < deadline) {
         Thread.sleep(400L);
         String sample = DeviceLibrary.defaultDevice();
         if (sample == null) {
            continue;
         }
         long t0 = System.nanoTime();
         if (!watcher.feed(sample)) {
            continue;
         }
         long detectMillis = (System.nanoTime() - t0) / 1000000L;
         System.out.println("CHANGE -> " + sample + "   (confirmed " + detectMillis + " ms after sampling)");

         long p0 = System.nanoTime();
         boolean prepared = DeviceLibrary.prepare(null);
         long prepareMillis = (System.nanoTime() - p0) / 1000000L;
         check(prepared, "prepare for the new default (" + prepareMillis + " ms, off the caller)");
         check(org.lwjgl.openal.AL.isCreated(), "the old context survived prepare");

         long a0 = System.nanoTime();
         backend.cleanup();
         DeviceLibrary fresh = new DeviceLibrary();
         soundLibrary.set(system, fresh);
         fresh.init();
         backend = fresh;
         long applyMillis = (System.nanoTime() - a0) / 1000000L;
         check(applyMillis < 25, "apply cost the caller " + applyMillis + " ms");
         check(play(system, wav), "audio plays after switching to " + sample);
         switched++;
      }
      System.out.println("switches followed = " + switched);
      system.cleanup();
      System.out.println("follow probe done");
      System.exit(switched > 0 ? 0 : 3);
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
         Thread.sleep(50L);
      }
      return false;
   }

   private static void check(boolean condition, String label) {
      if (!condition) {
         throw new AssertionError("FAILED: " + label);
      }
      System.out.println("  ok - " + label);
   }
}
