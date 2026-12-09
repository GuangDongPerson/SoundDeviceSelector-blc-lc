package com.daoke.snddev;

/**
 * Defines {@code com.daoke.snddev.library.DeviceLibrary} in a loader of its own, parented to the
 * game's loader.
 *
 * <p>Why a child loader instead of adding our class to the game loader: on JDK 17 the client's loader
 * has a protected {@code addURL}, and making it accessible is refused by the module system
 * ("java.base does not open java.net"); {@code Unsafe.defineClass} is gone since JDK 11. A child
 * loader needs none of that — it defines the class itself and resolves paulscode through the game
 * loader, so the superclass it links against is the very same class the client uses.
 *
 * <p><b>Two parents, in order.</b> {@link #loadClass} asks the game loader first (paulscode, LWJGL,
 * the client's own classes), then the <em>bootstrap</em> loader (this plugin's classes, which the
 * payload put on the bootstrap search path). The second step cannot be left to parent delegation:
 * Lunar's loader ({@code com.moonsworth.lunar.genesis.*}) answers only for the jars it knows about
 * and never falls through, so a plainly parent-delegating child got
 * {@code NoClassDefFoundError: com/daoke/snddev/DeviceState} on the first switch while the device
 * list and the default-endpoint read still worked — those touch nothing but OpenAL. Asking bootstrap
 * directly returns the same {@code DeviceState} class the agent holds, which is what keeps its
 * statics shared across the two loaders.
 */
public final class LibraryDefinition {
   private final ClassLoader game;

   public LibraryDefinition(ClassLoader game) {
      this.game = game;
   }

   /** @throws ClassNotFoundException when the library package is not in this build's bytes */
   public Class<?> define(String className) throws ClassNotFoundException {
      return Class.forName(className, true, new Loader(game));
   }

   private static final class Loader extends ClassLoader {
      Loader(ClassLoader game) {
         super(game);
      }

      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
         Class<?> known = findLoadedClass(name);
         if (known != null) {
            return known;
         }
         if (name.startsWith("com.daoke.snddev.library.")) {
            // Our own package: carried as bytes, defined here, never looked for anywhere else.
            Class<?> defined = findClass(name);
            if (resolve) {
               resolveClass(defined);
            }
            return defined;
         }
         ClassLoader game = getParent();
         if (game != null) {
            try {
               return game.loadClass(name);
            } catch (ClassNotFoundException notThere) {
               // Expected for this plugin's own classes; the bootstrap attempt below is the answer.
            } catch (Throwable other) {
               PluginLog.once("loader-" + name, "game loader refused " + name + ": " + other);
            }
         }
         Class<?> fromBootstrap = bootstrap(name);
         if (fromBootstrap != null) {
            return fromBootstrap;
         }
         // Test and IDE runs put the plugin on the application class path instead of the bootstrap
         // search path; the client never reaches this line.
         try {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
         } catch (Throwable notThere) {
            throw new ClassNotFoundException(name);
         }
      }

      @Override
      protected Class<?> findClass(String name) throws ClassNotFoundException {
         String path = name.replace('.', '/') + ".class";
         for (int i = 0; i < DeviceLibraryBytes.count(); i++) {
            if (path.equals(DeviceLibraryBytes.name(i))) {
               byte[] bytes = DeviceLibraryBytes.bytes(i);
               return defineClass(name, bytes, 0, bytes.length);
            }
         }
         throw new ClassNotFoundException(name);
      }

      /** {@code loader == null} is the bootstrap loader: the only one holding this plugin's jar. */
      private static Class<?> bootstrap(String name) {
         try {
            return Class.forName(name, false, null);
         } catch (Throwable notThere) {
            return null;
         }
      }
   }
}
