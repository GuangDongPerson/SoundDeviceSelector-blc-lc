package com.daoke.snddev;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * The part that actually talks to the client.
 *
 * <p>Everything here is reflection: this class is loaded by the bootstrap loader, the game's classes
 * are not, so a single {@code import net.minecraft...} would turn a working plugin into a
 * {@code NoClassDefFoundError} at attach time.
 *
 * <p>The device itself is opened by {@code DeviceLibrary}, which is compiled against paulscode and
 * LWJGL and therefore has to be defined <em>inside the game's loader</em>. That is the only class in
 * the jar that mentions those libraries, and its bytes are compiled into {@link DeviceLibraryBytes}
 * rather than shipped as a class entry: a class entry would be picked up by the bootstrap loader
 * first and fail to link its superclass, and a plain jar resource cannot be read from bootstrap at
 * all (see the note in build.py).
 *
 * <p><b>Why switching does not stall.</b> Opening an endpoint and creating a context costs well over
 * a hundred milliseconds here, and doing it inline is a visible freeze — that is exactly what the
 * first version did. So a switch is two steps on two threads: a worker calls
 * {@code DeviceLibrary.prepare(name)} (open + create, nothing else, the old context keeps playing),
 * and the client thread then only rebuilds the {@code SoundSystem} around the prepared context —
 * one {@code alcMakeContextCurrent}, one channel pool, and the retired context is destroyed later by
 * a background thread. What runs on the client thread is measured and logged on every switch.
 */
public final class SoundService implements DeviceBackend {
   private static final String LIBRARY_CLASS = "com.daoke.snddev.library.DeviceLibrary";

   private final Object applyLock = new Object();
   private final Object bindLock = new Object();
   private final ConfigFile config;
   /** Set in {@link #bootstrap}; polled from two threads, so the command and the watcher agree. */
   private volatile Lang chatLang;

   public SoundService(ConfigFile config) {
      this.config = config;
   }

   private volatile ClassLoader gameLoader;
   private volatile Class<?> mcClass;
   private volatile Field mcInstanceField;
   private volatile Field handlerField;
   private volatile Field managerField;
   private volatile Field systemField;
   private volatile Field libraryField;
   private volatile Field loadedField;
   private volatile Method scheduler;
   private static volatile boolean schedulerTakesCallable;
   private volatile boolean libraryInstalled;
   private volatile boolean registered;
   private volatile boolean chatNameTaken;
   private volatile boolean bindingWarned;
   private volatile String installError;
   private volatile String chatError;
   private volatile String lastFailure;
   private final DefaultWatcher defaultWatcher = new DefaultWatcher();
   private volatile String attempted;
   private volatile long attemptedAt;
   private volatile boolean switching;
   private volatile boolean refusedBusy;

   // ------------------------------------------------------------------ bootstrap

   /** Runs on a daemon thread started by the entry point. Never throws. */
   public void bootstrap(final Lang lang) {
      chatLang = lang;
      long deadline = System.currentTimeMillis() + 120000L;
      while (System.currentTimeMillis() < deadline) {
         try {
            if (gameLoader == null) {
               gameLoader = findGameLoader();
            }
            if (!libraryInstalled && gameLoader != null) {
               libraryInstalled = installLibrary(gameLoader);
            }
            if (!registered) {
               registered = registerCommand(lang);
            }
            boolean bound = managerField != null || bind();
            if (libraryInstalled && bound && (registered || chatNameTaken)) {
               break;
            }
         } catch (Throwable t) {
            PluginLog.warn("bootstrap step failed: " + t);
         }
         sleep(500L);
      }
      if (!libraryInstalled) {
         PluginLog.error("library not installed; device selection is unavailable", null);
      } else if (!registered && !chatNameTaken) {
         PluginLog.warn("chat router not found; /snd is unavailable until chat-commands loads");
      }
      PluginLog.info("ready: manager=" + (readManager() == null ? "absent"
            : readManager().getClass().getName()) + ", client loaded=" + isLoaded()
            + ", selection=" + label(DeviceState.device())
            + ", live=" + label(DeviceState.opened())
            + ", autoFollow=" + DeviceState.autoFollow()
            + ", config=" + config.path());
      pollLanguage();
      PluginLog.info("chat language: " + (chatLang == null ? "?" : chatLang.code()));
      watch(lang);
   }

   // ------------------------------------------------------------------ backend

   @Override
   public String[] devices() {
      Class<?> library = DeviceState.library();
      if (library == null) {
         return null;
      }
      try {
         return (String[]) library.getMethod("list").invoke(null);
      } catch (Throwable t) {
         PluginLog.once("devices", "device list failed: " + unwrap(t));
         return null;
      }
   }

   @Override
   public String current() {
      return DeviceState.device();
   }

   @Override
   public String systemDefault() {
      Class<?> library = DeviceState.library();
      if (library == null) {
         return null;
      }
      try {
         return (String) library.getMethod("defaultDevice").invoke(null);
      } catch (Throwable t) {
         PluginLog.once("defaultDevice", "system default unreadable: " + unwrap(t));
         return null;
      }
   }

   @Override
   public boolean autoFollow() {
      return DeviceState.autoFollow();
   }

   /** The query path's own disk read (spec §15.3.2): an answer must be current, not a poll old. */
   @Override
   public void refresh() {
      applyConfigChange();
      // The command thread answers before the watcher's next tick, so the language is re-read here
      // as well: a player who just switched the game to Chinese gets Chinese on the very first line.
      pollLanguage();
   }

   /**
    * Keeps the chat language in step with the game's own setting.
    *
    * <p>The client instance comes from the same static field {@link #bind()} found, so this costs
    * two reflective reads once the language field has been located, and the field references are
    * cached inside {@link GameLanguage}. Does nothing until the client is bound, which is why the
    * first answers of a fresh attach may still use the language guessed from {@code options.txt}.
    */
   private void pollLanguage() {
      Lang lang = chatLang;
      if (lang == null) {
         return;
      }
      lang.poll(clientInstance());
   }

   private Object clientInstance() {
      Field instanceField = mcInstanceField;
      if (instanceField == null) {
         return null;
      }
      try {
         return instanceField.get(null);
      } catch (Throwable t) {
         return null;
      }
   }

   /**
    * Applies an edit made in the launcher's settings page and switches to it.
    *
    * <p>Silent when the file did not change — {@link ConfigFile#refresh()} compares bytes, so the
    * common case costs one stat and one read of a few hundred bytes, which is nothing next to the
    * reflection the rest of this class does. Switching only on an actual device change keeps the
    * reconcile loop from re-opening a context every time the launcher rewrites the file for some
    * unrelated reason.
    */
   private void applyConfigChange() {
      String before = DeviceState.device();
      boolean autoBefore = DeviceState.autoFollow();
      if (!config.refresh()) {
         return;
      }
      if (!same(before, DeviceState.device())) {
         PluginLog.info("config: device " + label(before) + " -> " + label(DeviceState.device()));
         if (!switching) {
            select(DeviceState.device(), null);
         }
      } else if (autoBefore != DeviceState.autoFollow()) {
         PluginLog.info("config: autoFollow=" + DeviceState.autoFollow());
      }
   }

   @Override
   public String failure() {
      return lastFailure;
   }

   @Override
   public boolean busy() {
      return switching || refusedBusy;
   }

   /**
    * Starts a switch and returns as soon as it is accepted.
    *
    * <p>The heavy half runs on a worker thread, so the caller — a chat command, which runs on the
    * client thread — is never the one paying for the device open. The outcome arrives through
    * {@code observer} on the client thread, possibly after this method returned.
    */
   @Override
   public boolean select(final String target, final Observer observer) {
      final Class<?> library;
      synchronized (applyLock) {
         if (switching) {
            refusedBusy = true;
            return false;
         }
         refusedBusy = false;
         library = DeviceState.library();
         if (library == null || readManager() == null) {
            lastFailure = target;
            return false;
         }
         switching = true;
      }
      Thread worker = new Thread(new Runnable() {
         @Override
         public void run() {
            boolean prepared = false;
            try {
               Object result = library.getMethod("prepare", String.class).invoke(null, target);
               prepared = Boolean.TRUE.equals(result);
            } catch (Throwable t) {
               PluginLog.warn("prepare: " + unwrap(t));
            }
            if (!prepared) {
               switching = false;
               lastFailure = target;
               deliver(observer, false, target, target);
               return;
            }
            runOnClientThread(new Runnable() {
               @Override
               public void run() {
                  applyPrepared(target, observer);
               }
            });
         }
      }, "sound-device-prepare");
      worker.setDaemon(true);
      worker.start();
      return true;
   }

   /** Runs on the client thread. Only the cheap half of the switch happens here. */
   private void applyPrepared(String target, Observer observer) {
      boolean ok = false;
      String failure = null;
      try {
         synchronized (applyLock) {
            Object manager = readManager();
            if (manager == null) {
               failure = target;
            } else {
               String previous = DeviceState.device();
               DeviceState.setDevice(target);
               DeviceState.takeOpenError();
               long started = System.nanoTime();
               teardown(manager);
               ok = constructInto(manager);
               long micros = (System.nanoTime() - started) / 1000L;
               String openError = DeviceState.takeOpenError();
               if (ok && openError == null) {
                  save(target);
                  lastFailure = null;
                  PluginLog.info("switch ok: " + label(target)
                        + " — client thread spent " + (micros / 1000.0) + " ms");
               } else {
                  ok = false;
                  failure = openError != null ? openError : target;
                  lastFailure = failure;
                  PluginLog.warn("switch failed: " + failure + "; restoring " + label(previous));
                  DeviceState.setDevice(previous);
                  teardown(manager);
                  if (!constructInto(manager)) {
                     PluginLog.error("could not restore the previous sound system", null);
                  }
               }
            }
         }
      } catch (Throwable t) {
         PluginLog.error("apply failed", unwrap(t));
         failure = target;
      } finally {
         switching = false;
      }
      deliver(observer, ok, target, failure);
   }

   private void deliver(final Observer observer, final boolean ok, final String target,
         final String failure) {
      if (observer == null) {
         return;
      }
      runOnClientThread(new Runnable() {
         @Override
         public void run() {
            try {
               observer.settled(ok, target, failure);
            } catch (Throwable t) {
               PluginLog.warn("chat reply: " + t);
            }
         }
      });
   }

   // ------------------------------------------------------------------ reconcile / watcher

   /**
    * One loop, two cadences.
    *
    * <p>Fast: while the selection is "follow the system", it samples the endpoint Windows routes to
    * every 500 ms. The original complaint this plugin exists to answer is that the client never
    * notices that change on its own, so waiting seconds is the wrong order of magnitude. A change is
    * only acted on after two identical samples, because Windows moves the default in two steps
    * (role by role) and a mid-move sample is not a state worth switching to.
    *
    * <p>Slow: every 2.5 s it makes the live sound system match the selection. That covers the plugin
    * attaching to an already-running client (the saved device was not what that instance opened) and
    * the client rebuilding its own {@code SoundSystem} behind our back on a resource reload.
    */
   private void watch(final Lang lang) {
      long nextPoll = 0L;
      long nextConfig = 0L;
      long nextReconcile = 0L;
      while (true) {
         try {
            Thread.sleep(250L);
            long now = System.currentTimeMillis();
            if (now >= nextConfig) {
               nextConfig = now + 1000L;
               applyConfigChange();
               pollLanguage();
            }
            if (now >= nextPoll) {
               nextPoll = now + (followPolling() ? 500L : 5000L);
               pollDefault();
            }
            if (now >= nextReconcile) {
               nextReconcile = now + 2500L;
               if (!registered && !chatNameTaken) {
                  registered = registerCommand(lang);
               }
               reconcile();
            }
         } catch (InterruptedException e) {
            return;
         } catch (Throwable t) {
            PluginLog.once("watch", "watcher: " + t);
         }
      }
   }

   private boolean followPolling() {
      return DeviceState.autoFollow() && DeviceState.device() == null && !switching;
   }

   /**
    * Follows the Windows default endpoint.
    *
    * <p>{@code DeviceLibrary.defaultDevice()} reads the live endpoint list, where OpenAL Soft puts
    * the current default first. The obvious query — {@code ALC_DEFAULT_ALL_DEVICES_SPECIFIER} — is
    * answered from a cache taken at DLL load, so polling it can never see a change; that is why the
    * first version of this watcher appeared to work but never fired.
    */
   private void pollDefault() {
      if (DeviceState.library() == null || readManager() == null) {
         return;
      }
      String sample = systemDefault();
      if (sample == null) {
         return;
      }
      if (!DeviceState.autoFollow() || DeviceState.device() != null) {
         defaultWatcher.accept(sample);
         return;
      }
      if (!defaultWatcher.feed(sample)) {
         return;
      }
      if (switching) {
         PluginLog.info("system default moved to " + sample + " while a switch was running");
         return;
      }
      PluginLog.info("system default moved to " + sample + "; following it");
      select(null, null);
   }

   /** Makes the live system match the selection; cheap when it already does. */
   private void reconcile() {
      if (switching || DeviceState.library() == null || readManager() == null) {
         return;
      }
      // Gated on the manager existing, not on its `loaded` flag: that flag is false whenever the
      // client gave up on audio, which is one of the states this plugin has to be able to fix.
      String desired = DeviceState.device();
      String live = DeviceState.opened();
      if (!same(desired, live) && mayRetry(desired)) {
         PluginLog.info("selection is " + label(desired) + " but the live context is "
               + label(live) + " (client loaded=" + isLoaded() + "); rebuilding");
         select(desired, null);
      }
   }

   private static boolean same(String a, String b) {
      return a == null ? b == null : a.equals(b);
   }

   /**
    * A rebuild that fails rolls the selection back, but if the rollback target is gone too, device and
    * live context stay out of sync forever. Retrying that once every 30 s is enough to pick the
    * endpoint back up when it is replugged, and cheap enough not to thrash the audio thread.
    */
   private boolean mayRetry(String desired) {
      long now = System.currentTimeMillis();
      if (same(desired, attempted) && now - attemptedAt < 30000L) {
         return false;
      }
      attempted = desired;
      attemptedAt = now;
      return true;
   }

   private static String label(String device) {
      return device == null ? "<system default>" : device;
   }

   // ------------------------------------------------------------------ loader / library

   private static ClassLoader findGameLoader() {
      try {
         Class<?> launch = Class.forName("net.minecraft.launchwrapper.Launch", false,
               ClassLoader.getSystemClassLoader());
         Field field = launch.getDeclaredField("classLoader");
         field.setAccessible(true);
         Object loader = field.get(null);
         if (loader instanceof ClassLoader) {
            return (ClassLoader) loader;
         }
      } catch (Throwable ignored) {
         // Not a LaunchWrapper launch (or the field was renamed); fall through.
      }
      for (Thread thread : Thread.getAllStackTraces().keySet()) {
         ClassLoader candidate = thread.getContextClassLoader();
         if (candidate == null) {
            continue;
         }
         String name = candidate.getClass().getName();
         if (name.startsWith("sun.misc.") || name.startsWith("jdk.internal.")) {
            continue;
         }
         try {
            if (candidate.getResource("paulscode/sound/SoundSystem.class") != null) {
               return candidate;
            }
         } catch (Throwable ignored) {
         }
      }
      return ClassLoader.getSystemClassLoader();
   }

   private boolean installLibrary(ClassLoader loader) {
      try {
         Class<?> soundSystem = Class.forName("paulscode.sound.SoundSystem", false, loader);
         if (soundSystem == null) {
            return false;
         }
         Class<?> library = DeviceState.library();
         if (library == null) {
            library = defineLibrary(loader);
            DeviceState.setLibrary(library);
         }
         Class<?> config = Class.forName("paulscode.sound.SoundSystemConfig", true, loader);
         Object listObject = config.getMethod("getLibraries").invoke(null);
         if (listObject == null) {
            // Before the game's first SoundSystem, the library list is still null; create it so our
            // class is already first when linkDefaultLibrariesAndCodecs() appends the defaults.
            Field field = config.getDeclaredField("libraries");
            field.setAccessible(true);
            listObject = new java.util.LinkedList<Class<?>>();
            field.set(null, listObject);
            PluginLog.info("SoundSystemConfig.libraries was null; created it");
         }
         if (!(listObject instanceof List)) {
            PluginLog.error("SoundSystemConfig.getLibraries() is not a List", null);
            return false;
         }
         @SuppressWarnings("unchecked")
         List<Class<?>> libraries = (List<Class<?>>) listObject;
         synchronized (libraries) {
            libraries.remove(library);
            libraries.add(0, library);
         }
         PluginLog.info("library installed at index 0 (" + library.getName()
               + ", loader=" + loader.getClass().getName() + ", list=" + libraries.size() + ")");
         return true;
      } catch (Throwable t) {
         // The bootstrap loop retries every 500 ms; the same failure must not become 200 log lines.
         String why = String.valueOf(t);
         if (!why.equals(installError)) {
            installError = why;
            PluginLog.warn("installLibrary: " + why);
         }
         return false;
      }
   }

   /**
    * Defines {@code DeviceLibrary} in a loader whose parent is the game's.
    *
    * <p>The bytes come from {@link DeviceLibraryBytes} rather than from disk: the jar is on the
    * bootstrap search path, where {@code getResourceAsStream} returns null (verified in the live
    * client). The two-parent lookup — game loader first, bootstrap second — is what makes this work
    * on clients whose loader never falls through; see {@link LibraryDefinition}.
    */
   private Class<?> defineLibrary(ClassLoader parent) throws Exception {
      return new LibraryDefinition(parent).define(LIBRARY_CLASS);
   }

   // ------------------------------------------------------------------ binding

   private boolean bind() {
      synchronized (bindLock) {
         if (managerField != null && mcClass != null) {
            return true;
         }
         ClassLoader loader = gameLoader;
         if (loader == null) {
            return false;
         }
         try {
            Class<?> soundSystem = Class.forName("paulscode.sound.SoundSystem", false, loader);
            Class<?> mc = findMinecraftClass(loader);
            if (mc == null) {
               return false;
            }
            Field instanceField = null;
            for (Field field : allFields(mc)) {
               if (Modifier.isStatic(field.getModifiers()) && field.getType() == mc) {
                  instanceField = field;
                  break;
               }
            }
            if (instanceField == null) {
               return false;
            }
            instanceField.setAccessible(true);
            Object instance = instanceField.get(null);
            if (instance == null) {
               return false;
            }
            for (Field handlerCandidate : allFields(mc)) {
               Class<?> handlerType = handlerCandidate.getType();
               if (handlerType.isPrimitive() || handlerType.isArray()
                     || handlerType.getName().startsWith("java.")) {
                  continue;
               }
               Field managerCandidate = findManagerField(handlerType, soundSystem);
               if (managerCandidate == null) {
                  continue;
               }
               handlerCandidate.setAccessible(true);
               Object handler = handlerCandidate.get(instance);
               if (handler == null) {
                  continue;
               }
               Field system = findSystemField(managerCandidate.getType(), soundSystem);
               if (system == null) {
                  continue;
               }
               managerCandidate.setAccessible(true);
               Object manager = managerCandidate.get(handler);
               if (manager == null) {
                  continue;
               }
               mcClass = mc;
               mcInstanceField = instanceField;
               handlerField = handlerCandidate;
               managerField = managerCandidate;
               systemField = system;
               libraryField = findLibraryField(soundSystem, loader);
               loadedField = findLoadedField(manager.getClass());
               scheduler = findScheduler(mc);
               PluginLog.info("bound: " + mc.getName() + "." + handlerCandidate.getName() + " -> "
                     + manager.getClass().getName() + "." + system.getName()
                     + " (loaded field: " + (loadedField == null ? "?" : loadedField.getName()) + ")");
               return true;
            }
         } catch (Throwable t) {
            if (!bindingWarned) {
               bindingWarned = true;
               PluginLog.warn("bind: " + t);
            }
         }
         return false;
      }
   }

   private static Class<?> findMinecraftClass(ClassLoader loader) {
      String[] candidates = {"net.minecraft.client.Minecraft", "ave"};
      for (String name : candidates) {
         try {
            Class<?> type = Class.forName(name, false, loader);
            if (type != null) {
               return type;
            }
         } catch (Throwable ignored) {
         }
      }
      return null;
   }

   /** A field on {@code ownerType} whose own type declares a SoundSystem field: the SoundHandler. */
   private static Field findSystemField(Class<?> ownerType, Class<?> soundSystem) {
      for (Field field : allFields(ownerType)) {
         if (soundSystem.isAssignableFrom(field.getType())) {
            return field;
         }
      }
      return null;
   }

   /**
    * The {@code SoundSystem.soundLibrary} field: the library instance the system routes every call
    * through. Matched by name first and by type second, because a flattened client is free to rename
    * it.
    */
   private static Field findLibraryField(Class<?> soundSystem, ClassLoader loader) {
      Class<?> libraryType = null;
      try {
         libraryType = Class.forName("paulscode.sound.Library", false, loader);
      } catch (Throwable ignored) {
      }
      for (Field field : allFields(soundSystem)) {
         if (Modifier.isStatic(field.getModifiers())) {
            continue;
         }
         if ("soundLibrary".equals(field.getName())) {
            return field;
         }
         if (libraryType != null && libraryType.isAssignableFrom(field.getType())) {
            return field;
         }
      }
      return null;
   }

   /** The SoundManager field on the handler: its type is the one that owns a SoundSystem field. */
   private static Field findManagerField(Class<?> handlerType, Class<?> soundSystem) {
      for (Field field : allFields(handlerType)) {
         Class<?> type = field.getType();
         if (type.isPrimitive() || type.isArray() || type.getName().startsWith("java.")) {
            continue;
         }
         if (findSystemField(type, soundSystem) != null) {
            return field;
         }
      }
      return null;
   }

   private static Field findLoadedField(Class<?> managerType) {
      List<Field> booleans = new ArrayList<Field>();
      for (Field field : allFields(managerType)) {
         if (!Modifier.isStatic(field.getModifiers()) && field.getType() == boolean.class) {
            if ("loaded".equals(field.getName()) || "f".equals(field.getName())) {
               return field;
            }
            booleans.add(field);
         }
      }
      return booleans.size() == 1 ? booleans.get(0) : null;
   }

   /**
    * The client's "run this on the render thread" entry.
    *
    * <p>Matched by <b>parameter type</b>, never by name plus arity: {@code Minecraft} has two
    * {@code addScheduledTask} overloads — {@code (Runnable)} and {@code (Callable)} — with the same
    * name and the same parameter count. Picking by name+count returns whichever the JVM hands over
    * first, and invoking the {@code Callable} form with a {@code Runnable} throws
    * {@code IllegalArgumentException} inside the catch below, which is how a working switch turns
    * into "nothing happens and the log is clean" (spec §15.4.1).
    */
   private static Method findScheduler(Class<?> mc) {
      Method callableForm = null;
      for (Method method : mc.getMethods()) {
         Class<?>[] params = method.getParameterTypes();
         if (params.length != 1) {
            continue;
         }
         if (params[0] == Runnable.class) {
            schedulerTakesCallable = false;
            return method;
         }
         if (params[0] == Callable.class) {
            callableForm = method;
         }
      }
      schedulerTakesCallable = true;
      return callableForm;
   }

   private static List<Field> allFields(Class<?> type) {
      List<Field> out = new ArrayList<Field>();
      Class<?> current = type;
      while (current != null && current != Object.class) {
         for (Field field : current.getDeclaredFields()) {
            out.add(field);
         }
         current = current.getSuperclass();
      }
      return out;
   }

   private Object readManager() {
      try {
         Object instance = mcInstanceField.get(null);
         if (instance == null) {
            return null;
         }
         handlerField.setAccessible(true);
         Object handler = handlerField.get(instance);
         if (handler == null) {
            return null;
         }
         managerField.setAccessible(true);
         return managerField.get(handler);
      } catch (Throwable t) {
         return null;
      }
   }

   private boolean isLoaded() {
      try {
         Object manager = readManager();
         return manager != null && (loadedField == null || loadedField.getBoolean(manager));
      } catch (Throwable t) {
         return false;
      }
   }

   // ------------------------------------------------------------------ rebuild

   /**
    * Hands the audio state back without tearing the {@code SoundSystem} down.
    *
    * <p>Rebuilding the system is what used to stall the game: its constructor sleeps 200 ms
    * unconditionally (a "wait for the command thread" pause in {@code init(Class)}), and its
    * {@code cleanup()} polls up to five seconds for the command thread to die. None of that is
    * needed to move a context — the system and its threads are reusable, only the library's device
    * state has to be rebuilt. What is left here is a pointer read, a channel teardown, and a few map
    * clears.
    */
   private void teardown(Object manager) {
      Object system = readSystem(manager);
      if (system != null) {
         Object library = readLibrary(system);
         if (library != null) {
            try {
               library.getClass().getMethod("cleanup").invoke(library);
            } catch (Throwable t) {
               PluginLog.warn("library cleanup: " + unwrap(t));
            }
         }
         // The play list holds source names that died with the old context.
         clearCollections(system);
      }
      clearCollections(manager);
      setLoaded(manager, false);
   }

   /**
    * Brings the library back up on the prepared context.
    *
    * <p>Always a fresh library instance, never the one that was just torn down: a library that has
    * already handed its sources, buffers and channels to a destroyed context keeps enough stale
    * state that the first sound played after the switch fails inside OpenAL (an AL_INVALID_ENUM out
    * of {@code ChannelLWJGLOpenAL.play}). A new instance costs a constructor — no threads, no 200 ms
    * pause — and starts from empty tables, which is the state a freshly built {@code SoundSystem}
    * would have had.
    *
    * <p>Only a system built before this plugin attached still points at paulscode's stock library;
    * that one is cleaned first so its context is released before ours opens.
    */
   private boolean constructInto(Object manager) {
      Object system = readSystem(manager);
      if (system == null) {
         try {
            systemField.setAccessible(true);
            systemField.set(manager, construct(manager));
            system = readSystem(manager);
         } catch (Throwable t) {
            PluginLog.error("sound system construction failed", unwrap(t));
            return false;
         }
      }
      if (system == null) {
         return false;
      }
      try {
         Class<?> ours = DeviceState.library();
         if (ours == null) {
            return false;
         }
         Object previous = readLibrary(system);
         if (previous != null && !ours.isInstance(previous)) {
            try {
               previous.getClass().getMethod("cleanup").invoke(previous);
            } catch (Throwable t) {
               PluginLog.warn("stock library cleanup: " + unwrap(t));
            }
            PluginLog.info("replacing the stock library with " + ours.getName());
         }
         Object fresh = ours.getDeclaredConstructor().newInstance();
         setLibrary(system, fresh);
         fresh.getClass().getMethod("init").invoke(fresh);
         setLoaded(manager, true);
         return true;
      } catch (Throwable t) {
         PluginLog.error("sound system re-init failed", unwrap(t));
         return false;
      }
   }

   private Object readSystem(Object manager) {
      try {
         systemField.setAccessible(true);
         return systemField.get(manager);
      } catch (Throwable t) {
         return null;
      }
   }

   private Object readLibrary(Object system) {
      if (libraryField == null) {
         return null;
      }
      try {
         libraryField.setAccessible(true);
         return libraryField.get(system);
      } catch (Throwable t) {
         return null;
      }
   }

   private void setLibrary(Object system, Object library) throws Exception {
      libraryField.setAccessible(true);
      libraryField.set(system, library);
   }

   private Object construct(Object manager) throws Exception {
      Class<?> impl = systemField.getType();
      try {
         Constructor<?> constructor = impl.getDeclaredConstructor(manager.getClass());
         constructor.setAccessible(true);
         return constructor.newInstance(manager);
      } catch (NoSuchMethodException e) {
         Constructor<?> constructor = impl.getDeclaredConstructor();
         constructor.setAccessible(true);
         return constructor.newInstance();
      }
   }

   private void setLoaded(Object manager, boolean value) {
      if (loadedField == null) {
         return;
      }
      try {
         loadedField.setAccessible(true);
         loadedField.setBoolean(manager, value);
      } catch (Throwable ignored) {
      }
   }

   /**
    * Bookkeeping inside SoundManager: the maps and lists that remember what is playing. They point at
    * source names that died with the old library, so they are dropped with it. Only container fields
    * are touched — settings and the handler reference stay where they are.
    */
   private void clearCollections(Object manager) {
      for (Field field : allFields(manager.getClass())) {
         if (Modifier.isStatic(field.getModifiers())) {
            continue;
         }
         Class<?> type = field.getType();
         boolean multimap = "com.google.common.collect.Multimap".equals(type.getName());
         if (!Map.class.isAssignableFrom(type) && !Collection.class.isAssignableFrom(type)
               && !multimap) {
            continue;
         }
         try {
            field.setAccessible(true);
            Object value = field.get(manager);
            if (value == null) {
               continue;
            }
            if (value instanceof Map) {
               ((Map<?, ?>) value).clear();
            } else if (value instanceof Collection) {
               ((Collection<?>) value).clear();
            } else {
               value.getClass().getMethod("clear").invoke(value);
            }
         } catch (Throwable ignored) {
         }
      }
   }

   /**
    * Runs {@code task} on the client thread.
    *
    * @return true when it went into the client's queue; false when it had to run on a private thread
    *         because no scheduler was reachable. The fallback is logged (once) rather than silent:
    *         the game objects it touches are then modified off-thread, which is legitimate here — the
    *         ALC context is process-wide and the maps are cleared under our own lock — but nobody
    *         should have to guess later why the thread name in a stack trace is not "Client thread".
    */
   private boolean runOnClientThread(Runnable task) {
      Method method = scheduler;
      if (method != null) {
         try {
            Object instance = mcInstanceField == null ? null : mcInstanceField.get(null);
            if (instance != null) {
               method.invoke(instance, schedulerTakesCallable
                     ? java.util.concurrent.Executors.callable(task) : task);
               return true;
            }
         } catch (Throwable t) {
            PluginLog.once("schedule", "addScheduledTask failed: " + unwrap(t));
         }
      }
      PluginLog.once("schedule-fallback", "no client-thread scheduler; applying on a worker thread");
      Thread thread = new Thread(task, "sound-device-apply");
      thread.setDaemon(true);
      thread.start();
      return false;
   }

   // ------------------------------------------------------------------ command registration

   private boolean registerCommand(Lang lang) {
      try {
         int result = ChatBridge.register(this, lang);
         if (result == ChatBridge.NAME_TAKEN) {
            chatNameTaken = true;   // permanent until that other plugin goes away; stop retrying
            return false;
         }
         return result == ChatBridge.REGISTERED;
      } catch (Throwable t) {
         // Chat classes missing, or the router is not up yet. Retried by the watcher; log once so a
         // permanent failure does not hide behind a silent `return false`.
         String why = String.valueOf(t);
         if (!why.equals(chatError)) {
            chatError = why;
            PluginLog.warn("chat registration unavailable: " + why);
         }
         return false;
      }
   }

   // ------------------------------------------------------------------ persistence

   /**
    * Reads the settings file once.
    *
    * <p>Only for callers without a service instance; the service owns a {@link ConfigFile} and reads
    * through it, so the bytes it has already applied are known (spec §15.3.3). A missing file is not
    * an error: it means nothing has been changed yet, and the code default — follow the system —
    * applies.
    */
   public static void loadConfig(Path file) {
      ConfigFile config = new ConfigFile(file);
      boolean applied = config.refresh();
      PluginLog.info("config=" + file + " (" + (applied ? "loaded" : "absent or unchanged") + ")");
   }

   private void save(String device) {
      byte[] written = ConfigFile.write(config.path(), device, DeviceState.autoFollow());
      if (written != null) {
         config.acknowledge(written);
      }
   }

   /**
    * The write itself, without the service. Public because it is the one piece of persistence that
    * can be exercised without a client.
    *
    * @return the bytes that reached disk, or {@code null} if the write failed
    */
   public static byte[] persist(Path file, String device, boolean autoFollow) {
      return ConfigFile.write(file, device, autoFollow);
   }

   // ------------------------------------------------------------------ helpers

   private static Throwable unwrap(Throwable t) {
      if (t instanceof InvocationTargetException && t.getCause() != null) {
         return t.getCause();
      }
      return t;
   }

   private static void sleep(long millis) {
      try {
         Thread.sleep(millis);
      } catch (InterruptedException ignored) {
      }
   }
}
