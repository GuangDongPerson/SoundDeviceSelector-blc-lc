package com.daoke.snddev.library;

import com.daoke.snddev.DeviceState;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

import org.lwjgl.BufferUtils;
import org.lwjgl.MemoryUtil;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCcontext;
import org.lwjgl.openal.ALCdevice;
import paulscode.sound.Channel;
import paulscode.sound.ListenerData;
import paulscode.sound.SoundSystemConfig;
import paulscode.sound.SoundSystemException;
import paulscode.sound.libraries.LibraryLWJGLOpenAL;

/**
 * A drop-in replacement for paulscode's OpenAL library that can open a named endpoint.
 *
 * <p>Why this exists: {@code LibraryLWJGLOpenAL.init()} calls {@code AL.create()} with no device
 * name, so the context always lands on whatever Windows considers the default. LWJGL's
 * {@code AL.create(String,...)} can pass a name, but LWJGL encodes it as UTF-8 while OpenAL Soft
 * compares it against endpoints it enumerated in the process ANSI code page. On a Chinese system
 * every endpoint name is GBK bytes, so the UTF-8 copy never matches anything and the open fails
 * outright. The only way through is the raw ALC entry point with the original bytes, which is what
 * this class does: {@code alcOpenDevice} is called reflectively on the byte array that
 * {@code alcGetString(ALC_ALL_DEVICES_SPECIFIER)} handed back, so the bytes are never re-encoded.
 *
 * <p>Readback of the opened endpoint is not possible: this OpenAL build answers
 * {@code alcGetString(device, ALC_DEVICE_SPECIFIER)} with the implementation name ("OpenAL Soft")
 * for every device handle. Success is therefore judged by the handle and the ALC error queue only,
 * both of which the DLL reports correctly (an unknown name returns NULL plus ALC_INVALID_DEVICE).
 *
 * <p><b>Switching without a stall.</b> {@code alcCreateContext} costs ~55 ms here (it brings up a
 * mixer thread and activates the endpoint through COM) and {@code AL.create()} adds another ~55 ms
 * of stub and capability probing. Paying that on the client thread is a visible freeze. So the
 * expensive half is split off into {@link #prepare(String)}, which opens the device and creates the
 * context on a worker thread <em>without making it current</em> — the running context keeps playing
 * throughout — and {@link #init()} then only makes that context current (~1 ms), rebuilds the
 * channel pool (~1 ms) and points LWJGL's statics at it. The retired context is destroyed later by
 * a background "undertaker", never on the caller.
 *
 * <p>Loaded by the <em>game's</em> class loader, not bootstrap: its superclass lives on the game
 * classpath. The plugin feeds it the saved device name through {@link DeviceState}.
 */
public class DeviceLibrary extends LibraryLWJGLOpenAL {
   private static final int ALC_ALL_DEVICES_SPECIFIER = 0x1013;
   private static final int ALC_DEFAULT_ALL_DEVICES_SPECIFIER = 0x1012;

   private static final int AL_POSITION = 0x1004;
   private static final int AL_VELOCITY = 0x1006;
   private static final int AL_ORIENTATION = 0x100F;
   private static final int AL_PITCH = 0x1003;

   private static final Charset ANSI = ansiCharset();
   private static final Object LIST_LOCK = new Object();

   /**
    * Guards every call that depends on <em>which</em> context is current: the ALC bindings are only
    * valid between {@code AL.create()} and {@code AL.destroy()}, and the watcher and the chat
    * command enumerate from other threads. Without this, an unlucky interleaving calls through a
    * stale function pointer and takes the JVM down with an access violation.
    */
   private static final Object ALC_LOCK = new Object();

   /** Serialises {@link #prepare}: one pending context at a time, newest request wins. */
   private static final Object PREPARE_LOCK = new Object();
   private static final Object BURY_LOCK = new Object();
   private static final ArrayDeque<long[]> GRAVEYARD = new ArrayDeque<long[]>();

   private static final Field LISTENER_POSITION = field("listenerPositionAL");
   private static final Field LISTENER_ORIENTATION = field("listenerOrientation");
   private static final Field LISTENER_VELOCITY = field("listenerVelocity");
   private static final Field PITCH_SUPPORTED = field("alPitchSupported");

   private static Method getString;
   private static Method openDevice;
   private static Method createContext;
   private static Method makeContextCurrent;
   private static Method destroyContext;
   private static Method closeDevice;
   private static Method getError;
   private static boolean rawUnavailable;
   private static List<Entry> cachedEntries;
   private static long cachedAt;

   /**
    * A device and context that are open but <em>not</em> current. Held here because the loader that
    * owns this class is the only one that can touch it; the plugin reaches it by reflection.
    */
   private static long pendingDevice;
   private static long pendingContext;
   private static String pendingName;

   private static Thread undertaker;
   private static int retired;

   private long rawDevice;
   private long rawContext;
   private boolean stateInstalled;
   /**
    * The pair the previous library used, parked by {@link #cleanup()} for the next one to retire.
    *
    * <p>Static, not per instance, because a switch deliberately installs a <em>new</em> library: the
    * parked pair belongs to the instance that is being discarded, and the instance that adopts the
    * replacement is the one that has to bury it. Per instance, the pair would be orphaned and its
    * endpoint left open.
    *
    * <p>Parked rather than destroyed in cleanup: if the replacement never becomes current, this pair
    * is still the one LWJGL points at and still the one playing, so destroying it there would leave
    * both dangling.
    */
   private static long retiredDevice;
   private static long retiredContext;

   public DeviceLibrary() throws SoundSystemException {
      super();
   }

   // ------------------------------------------------------------------ prepare / adopt

   /**
    * Opens {@code name} — {@code null} meaning "whatever Windows routes to now" — and creates a
    * context for it, <em>without</em> making it current.
    *
    * <p>Called from a worker thread. Both halves are slow (device activation plus a mixer thread) and
    * neither disturbs the context that is playing, which is the whole point: the switch happens
    * later, in {@link #init()}, for the price of one {@code alcMakeContextCurrent}.
    *
    * @return false when the endpoint is gone or refuses to open; nothing was changed
    */
   public static boolean prepare(String name) {
      synchronized (PREPARE_LOCK) {
         discardPending();
         if (!AL.isCreated()) {
            DeviceState.log("prepare: no OpenAL context to switch away from");
            return false;
         }
         byte[] raw = null;
         if (name != null) {
            Entry entry = findFresh(name);
            if (entry == null) {
               DeviceState.log("prepare: not in the live device list: " + name);
               return false;
            }
            raw = entry.raw;
         }
         clearError(0L);   // drain whatever the previous device left behind
         long device = raw == null ? rawOpenDefault() : rawOpen(raw);
         if (device == 0L) {
            DeviceState.log("prepare: alcOpenDevice returned NULL for "
                  + (name == null ? "<system default>" : name));
            return false;
         }
         long context = rawCreateContext(device);
         if (context == 0L) {
            DeviceState.log("prepare: alcCreateContext failed for " + name);
            rawClose(device);
            return false;
         }
         pendingDevice = device;
         pendingContext = context;
         pendingName = name;
         DeviceState.log("prepared " + label(name) + " (0x" + Long.toHexString(device) + ")");
         return true;
      }
   }

   /** Drops a prepared context that will never be adopted. */
   public static void discardPending() {
      synchronized (PREPARE_LOCK) {
         long context = pendingContext;
         long device = pendingDevice;
         pendingContext = 0L;
         pendingDevice = 0L;
         pendingName = null;
         if (context != 0L) {
            rawDestroyContext(context);
         }
         if (device != 0L) {
            rawClose(device);
         }
      }
   }

   private static String label(String name) {
      return name == null ? "<system default>" : name;
   }

   // ------------------------------------------------------------------ init / cleanup

   @Override
   public void init() throws SoundSystemException {
      synchronized (ALC_LOCK) {
         if (pendingContext != 0L && AL.isCreated()) {
            long device = pendingDevice;
            long context = pendingContext;
            String name = pendingName;
            pendingDevice = 0L;
            pendingContext = 0L;
            pendingName = null;
            DeviceState.log("adopting prepared context for " + label(name));
            long started = System.nanoTime();
            swapTo(device, context, name);
            DeviceState.log("adopt took " + (System.nanoTime() - started) / 1000000 + " ms");
            return;
         }
         coldOpen();
      }
   }

   /**
    * Opens from scratch. Used on the first init of the process (where nothing is bound yet) and as
    * the recovery path when a prepared context turned out to be unusable.
    */
   private void coldOpen() throws SoundSystemException {
      // A prepared context is only usable while LWJGL still holds the ALC bindings. Replacing a
      // stock library destroys them, so that path has to drop the preparation and open again.
      discardPending();
      if (!AL.isCreated()) {
         try {
            AL.create();
         } catch (Throwable t) {
            throw new SoundSystemException("OpenAL unavailable: " + t, 101);
         }
         rawDevice = handleOfDevice(AL.getDevice());
         rawContext = handleOfContext(AL.getContext());
         stateInstalled = false;
         DeviceState.setAudioReady(true);
         DeviceState.log("LWJGL opened the default endpoint (0x" + Long.toHexString(rawDevice) + ")");
      }
      String wanted = DeviceState.device();
      if (wanted == null) {
         DeviceState.noteOpened(null);
         installIfNeeded();
         return;
      }
      Entry entry = findFresh(wanted);
      if (entry == null) {
         DeviceState.log("device not in the current list: " + wanted);
         DeviceState.noteOpenError(wanted);
         installIfNeeded();
         return;
      }
      clearError(0L);
      long device = rawOpen(entry.raw);
      if (device == 0L) {
         DeviceState.log("alcOpenDevice returned NULL for " + wanted);
         DeviceState.noteOpenError(wanted);
         installIfNeeded();
         return;
      }
      long context = rawCreateContext(device);
      if (context == 0L) {
         DeviceState.log("alcCreateContext failed for " + wanted);
         rawClose(device);
         DeviceState.noteOpenError(wanted);
         installIfNeeded();
         return;
      }
      DeviceState.log("opened " + wanted + " (0x" + Long.toHexString(device) + ")");
      swapTo(device, context, wanted);
   }

   /**
    * Makes {@code context} current and rebuilds everything that is bound to a context.
    *
    * <p>The pair it replaces is retired rather than destroyed here: destroying a context stops its
    * mixer thread and releases the endpoint through COM, and neither belongs on the caller.
    */
   private void swapTo(long device, long context, String name) throws SoundSystemException {
      long oldContext = rawContext;
      long oldDevice = rawDevice;
      if (retiredContext != 0L || retiredDevice != 0L) {
         oldContext = retiredContext;
         oldDevice = retiredDevice;
      }
      if (!rawMakeContextCurrent(context)) {
         DeviceState.log("alcMakeContextCurrent failed for " + label(name));
         rawDestroyContext(context);
         rawClose(device);
         if (oldContext != 0L) {
            rawMakeContextCurrent(oldContext);   // put the working context back
         }
         DeviceState.noteOpenError(name);
         throw new SoundSystemException("alcMakeContextCurrent failed", 101);
      }
      retiredContext = 0L;
      retiredDevice = 0L;
      rawDevice = device;
      rawContext = context;
      stateInstalled = false;
      syncLwjgl(device, context);
      DeviceState.setAudioReady(true);
      DeviceState.noteOpened(name);
      installState();
      if ((oldContext != 0L || oldDevice != 0L) && (oldContext != context || oldDevice != device)) {
         bury(oldContext, oldDevice);
      }
   }

   @Override
   public void cleanup() {
      // A plugin-initiated switch always has a prepared context waiting. That is the one case where
      // the context must stay alive until the replacement is current, so it is also the test for
      // "hot" — no extra flag has to be kept in sync between the two class loaders.
      boolean hot = pendingContext != 0L;
      try {
         synchronized (ALC_LOCK) {
            stopChannels();
            drop(sourceMap);
            drop(bufferMap);
            long context = rawContext;
            long device = rawDevice;
            rawContext = 0L;
            rawDevice = 0L;
            stateInstalled = false;
            drop(streamingChannels);
            drop(normalChannels);
            if (hot) {
               retiredContext = context;
               retiredDevice = device;
            } else if (AL.isCreated()) {
               // AL.destroy() owns the live pair: syncLwjgl() pointed LWJGL's statics at it, so
               // letting it do the destroy is what keeps a resource reload from double-freeing it.
               // A pair parked by a failed adoption is not that pair and has to go first.
               long parkedContext = retiredContext;
               long parkedDevice = retiredDevice;
               retiredContext = 0L;
               retiredDevice = 0L;
               destroyPair(parkedContext, parkedDevice);
               drainGraveyard();
               super.cleanup();
            } else {
               retiredContext = 0L;
               retiredDevice = 0L;
               destroyPair(context, device);
               drainGraveyard();
            }
         }
      } catch (Throwable t) {
         // paulscode's own teardown is allowed to complain; it must not stop us from marking audio
         // down, and the caller catches this as an abort of the whole cleanup.
         DeviceState.log("cleanup: " + t);
      } finally {
         DeviceState.setAudioReady(false);
      }
   }

   /** Stops the feeder threads while their context is still current. */
   private void stopChannels() {
      try {
         for (Channel channel : new ArrayList<Channel>(streamingChannels)) {
            try {
               channel.cleanup();
            } catch (Throwable t) {
               DeviceState.log("streaming channel cleanup: " + t);
            }
         }
      } catch (Throwable ignored) {
      }
      try {
         for (Channel channel : new ArrayList<Channel>(normalChannels)) {
            try {
               channel.cleanup();
            } catch (Throwable t) {
               DeviceState.log("channel cleanup: " + t);
            }
         }
      } catch (Throwable ignored) {
      }
   }

   private void installIfNeeded() {
      if (!stateInstalled) {
         installState();
      }
   }

   private void drop(Object table) {
      try {
         if (table instanceof java.util.Map) {
            ((java.util.Map<?, ?>) table).clear();
         } else if (table instanceof java.util.Collection) {
            ((java.util.Collection<?>) table).clear();
         }
      } catch (Throwable ignored) {
      }
   }

   // ------------------------------------------------------------------ LWJGL statics

   /**
    * Points LWJGL's statics at the context that is now current.
    *
    * <p>Two things are needed, and skipping either one breaks teardown in a way that only shows up on
    * the next resource-pack reload:
    *
    * <ul>
    *   <li>{@code AL.context}/{@code AL.device} are what {@code AL.destroy()} destroys and closes.
    *       Left alone they name the context we just retired, so the next destroy would free a dead
    *       handle.</li>
    *   <li>{@code ALC10.contexts}/{@code ALC10.devices} are how {@code alcGetContextsDevice} resolves
    *       a context to its device, and {@code alcDestroyContext} dereferences the result without a
    *       null check. An object we constructed ourselves is in neither table, which is a
    *       {@code NullPointerException} during cleanup.</li>
    * </ul>
    *
    * <p>The handle constructors and {@code addContext} are package-private, hence reflection.
    */
   private static void syncLwjgl(long device, long context) {
      try {
         Constructor<ALCcontext> contextCtor = ALCcontext.class.getDeclaredConstructor(long.class);
         contextCtor.setAccessible(true);
         ALCcontext contextObject = contextCtor.newInstance(context);
         markValid(contextObject);

         Constructor<ALCdevice> deviceCtor = ALCdevice.class.getDeclaredConstructor(long.class);
         deviceCtor.setAccessible(true);
         ALCdevice deviceObject = deviceCtor.newInstance(device);
         markValid(deviceObject);

         register("contexts", context, contextObject);
         register("devices", device, deviceObject);
         addContext(deviceObject, contextObject);

         setStaticField(AL.class, "context", contextObject);
         setStaticField(AL.class, "device", deviceObject);
      } catch (Throwable t) {
         DeviceState.log("could not retarget LWJGL statics: " + t);
      }
   }

   private static void register(String fieldName, long handle, Object value) {
      try {
         Field field = ALC10.class.getDeclaredField(fieldName);
         field.setAccessible(true);
         Object table = field.get(null);
         if (table instanceof java.util.Map) {
            @SuppressWarnings("unchecked")
            java.util.Map<Long, Object> map = (java.util.Map<Long, Object>) table;
            map.put(Long.valueOf(handle), value);
         }
      } catch (Throwable t) {
         DeviceState.log("ALC10." + fieldName + ": " + t);
      }
   }

   private static void addContext(ALCdevice device, ALCcontext context) {
      try {
         Method method = ALCdevice.class.getDeclaredMethod("addContext", ALCcontext.class);
         method.setAccessible(true);
         method.invoke(device, context);
      } catch (Throwable t) {
         DeviceState.log("device.addContext: " + t);
      }
   }

   private static void forget(long context) {
      if (context == 0L) {
         return;
      }
      try {
         Field field = ALC10.class.getDeclaredField("contexts");
         field.setAccessible(true);
         Object table = field.get(null);
         if (table instanceof java.util.Map) {
            ((java.util.Map<?, ?>) table).remove(Long.valueOf(context));
         }
      } catch (Throwable ignored) {
         // A stale entry is a few bytes; failing to drop it is not worth a log line per switch.
      }
   }

   private static void setStaticField(Class<?> type, String name, Object value) {
      try {
         Field field = type.getDeclaredField(name);
         field.setAccessible(true);
         field.set(null, value);
      } catch (Throwable t) {
         DeviceState.log(type.getSimpleName() + "." + name + ": " + t);
      }
   }

   private static void markValid(Object contextObject) {
      try {
         Field valid = contextObject.getClass().getDeclaredField("valid");
         valid.setAccessible(true);
         valid.setBoolean(contextObject, true);
      } catch (Throwable ignored) {
      }
   }

   private static long handleOfContext(Object context) {
      if (context == null) {
         return 0L;
      }
      try {
         Field field = context.getClass().getDeclaredField("context");
         field.setAccessible(true);
         return field.getLong(context);
      } catch (Throwable t) {
         DeviceState.log("context handle: " + t);
         return 0L;
      }
   }

   private static long handleOfDevice(Object device) {
      if (device == null) {
         return 0L;
      }
      try {
         Field field = device.getClass().getDeclaredField("device");
         field.setAccessible(true);
         return field.getLong(device);
      } catch (Throwable t) {
         DeviceState.log("device handle: " + t);
         return 0L;
      }
   }

   // ------------------------------------------------------------------ retirement

   /**
    * Hands a context to the undertaker.
    *
    * <p>Delayed on purpose: the switch that just happened is still finishing on the client thread,
    * and stopping a mixer thread right next to it would show up as a frame of jitter.
    */
   private static void bury(long context, long device) {
      if (context == 0L && device == 0L) {
         return;
      }
      synchronized (BURY_LOCK) {
         GRAVEYARD.add(new long[] {context, device});
         BURY_LOCK.notifyAll();
         // Restarted when it is gone: one failure inside the loop must not leave every later
         // context — and the endpoint it holds open — behind.
         if (undertaker == null || !undertaker.isAlive()) {
            Thread thread = new Thread(new Runnable() {
               @Override
               public void run() {
                  undertakerLoop();
               }
            }, "sound-device-retire");
            thread.setDaemon(true);
            undertaker = thread;
            thread.start();
         }
      }
   }

   private static void undertakerLoop() {
      while (true) {
         try {
            long[] pair;
            synchronized (BURY_LOCK) {
               while (GRAVEYARD.isEmpty()) {
                  BURY_LOCK.wait();
               }
               pair = GRAVEYARD.poll();
            }
            Thread.sleep(250L);
            synchronized (ALC_LOCK) {
               destroyPair(pair[0], pair[1]);
            }
            DeviceState.log("retired the previous context (" + retired + " so far)");
         } catch (InterruptedException e) {
            return;
         } catch (Throwable t) {
            try {
               DeviceState.log("retire failed: " + t);
            } catch (Throwable ignored) {
               // Logging is not worth dying for.
            }
         }
      }
   }

   /** How many contexts have been torn down off the client thread. Diagnostics and the harness. */
   public static int retiredCount() {
      return retired;
   }

   /**
    * Destroys whatever the undertaker still has queued.
    *
    * <p>Called from the cold teardown, just before {@code AL.destroy()}: a process that exits with
    * contexts still queued leaves their devices open, and the next {@code AL.destroy()} would reset
    * the very stubs the undertaker needs a moment later.
    */
   private static void drainGraveyard() {
      while (true) {
         long[] pair;
         synchronized (BURY_LOCK) {
            pair = GRAVEYARD.poll();
         }
         if (pair == null) {
            return;
         }
         destroyPair(pair[0], pair[1]);
      }
   }

   private static void destroyPair(long context, long device) {
      if (context == 0L && device == 0L) {
         return;
      }
      if (context != 0L) {
         rawDestroyContext(context);
         forget(context);
      }
      if (device != 0L) {
         rawClose(device);
      }
      retired++;
   }

   /** The half of {@code LibraryLWJGLOpenAL.init()} that follows {@code AL.create()}. */
   private void installState() {
      try {
         ListenerData data = this.listener;
         FloatBuffer position = BufferUtils.createFloatBuffer(3);
         position.put(new float[] {data.position.x, data.position.y, data.position.z});
         position.flip();
         FloatBuffer orientation = BufferUtils.createFloatBuffer(6);
         orientation.put(new float[] {data.lookAt.x, data.lookAt.y, data.lookAt.z,
               data.up.x, data.up.y, data.up.z});
         orientation.flip();
         FloatBuffer velocity = BufferUtils.createFloatBuffer(3);
         velocity.put(new float[] {0f, 0f, 0f});
         velocity.flip();

         // Not cosmetic: setListenerPosition() writes into these buffers on every tick, and the
         // base class never re-creates them outside init().
         set(LISTENER_POSITION, position);
         set(LISTENER_ORIENTATION, orientation);
         set(LISTENER_VELOCITY, velocity);

         AL10.alListener(AL_POSITION, position);
         AL10.alListener(AL_ORIENTATION, orientation);
         AL10.alListener(AL_VELOCITY, velocity);
         AL10.alDopplerFactor(SoundSystemConfig.getDopplerFactor());
         AL10.alDopplerVelocity(SoundSystemConfig.getDopplerVelocity());

         for (int i = 0; i < SoundSystemConfig.getNumberStreamingChannels(); i++) {
            Channel channel = createChannel(1);
            if (channel == null) {
               break;
            }
            streamingChannels.add(channel);
         }
         for (int i = 0; i < SoundSystemConfig.getNumberNormalChannels(); i++) {
            Channel channel = createChannel(0);
            if (channel == null) {
               break;
            }
            normalChannels.add(channel);
         }
         int error = AL10.alGetError();
         if (error != AL10.AL_NO_ERROR) {
            DeviceState.log("listener setup raised AL error " + error);
         }
         probePitch();
         stateInstalled = true;
         DeviceState.log("listener and " + normalChannels.size() + " normal / "
               + streamingChannels.size() + " streaming channels ready");
      } catch (Throwable t) {
         DeviceState.log("installState failed: " + t);
      }
   }

   /**
    * Repeats the base class's AL_PITCH probe. Skipping it leaves the static flag at its default of
    * {@code true}, which makes {@code Source.setPitch} throw on a driver that really does not
    * support pitch — and Minecraft sets pitch on nearly every sound.
    */
   private void probePitch() {
      boolean supported = false;
      try {
         if (!normalChannels.isEmpty()) {
            Channel channel = normalChannels.get(normalChannels.size() > 1 ? 1 : 0);
            Field source = channel.getClass().getDeclaredField("ALSource");
            source.setAccessible(true);
            Object buffer = source.get(channel);
            int id = ((IntBuffer) buffer).get(0);
            AL10.alSourcef(id, AL_PITCH, 1.0f);
            supported = AL10.alGetError() == AL10.AL_NO_ERROR;
         }
      } catch (Throwable t) {
         DeviceState.log("pitch probe: " + t);
      }
      setStatic(PITCH_SUPPORTED, supported);
      if (!supported) {
         DeviceState.log("AL_PITCH is not supported by this endpoint");
      }
   }

   private void set(Field field, Object value) {
      if (field == null) {
         return;
      }
      try {
         field.set(this, value);
      } catch (Throwable t) {
         DeviceState.log("listener buffer: " + t);
      }
   }

   private static void setStatic(Field field, boolean value) {
      if (field == null) {
         return;
      }
      try {
         field.setBoolean(null, value);
      } catch (Throwable ignored) {
      }
   }

   private static Field field(String name) {
      try {
         Field field = LibraryLWJGLOpenAL.class.getDeclaredField(name);
         field.setAccessible(true);
         return field;
      } catch (Throwable t) {
         DeviceState.log("field " + name + ": " + t);
         return null;
      }
   }

   // ------------------------------------------------------------------ device list

   /** @return the live device names, or {@code null} when no context is up to enumerate them */
   public static String[] list() {
      List<Entry> entries = entries();
      if (entries == null) {
         return null;
      }
      String[] names = new String[entries.size()];
      for (int i = 0; i < names.length; i++) {
         names[i] = entries.get(i).name;
      }
      return names;
   }

   /**
    * The endpoint Windows currently routes to, or {@code null}.
    *
    * <p>Not {@code ALC_DEFAULT_ALL_DEVICES_SPECIFIER}: this OpenAL build answers that from a cache
    * taken when the DLL initialised, so it keeps reporting the endpoint that was default at process
    * start and never notices a change — verified here by moving the Windows default three times
    * while polling it (80 samples, no change, while the game itself kept playing on the old one).
    * {@code ALC_ALL_DEVICES_SPECIFIER} <em>is</em> re-enumerated on every call, and OpenAL Soft puts
    * the default endpoint first in that list, so the first entry is the live answer and is also
    * what the "follow the system" watcher compares against.
    */
   public static String defaultDevice() {
      synchronized (ALC_LOCK) {
         if (!AL.isCreated()) {
            return null;
         }
         String live = firstName(rawBytes(0L, ALC_ALL_DEVICES_SPECIFIER));
         if (live != null) {
            return live;
         }
         // Enumerate-all is an extension; without it fall back to the (cached) default specifier.
         return firstName(rawBytes(0L, ALC_DEFAULT_ALL_DEVICES_SPECIFIER));
      }
   }

   private static byte[] rawBytes(long device, int param) {
      ByteBuffer buffer = rawString(device, param);
      return buffer == null ? null : toBytes(buffer);
   }

   private static String firstName(byte[] bytes) {
      if (bytes == null) {
         return null;
      }
      int end = 0;
      while (end < bytes.length && bytes[end] != 0) {
         end++;
      }
      return end == 0 ? null : new String(bytes, 0, end, ANSI);
   }

   private Entry find(String name) {
      List<Entry> entries = entries();
      if (entries == null) {
         return null;
      }
      for (Entry entry : entries) {
         if (entry.name.equals(name)) {
            return entry;
         }
      }
      return null;
   }

   private static Entry findFresh(String name) {
      for (Entry entry : entriesFresh()) {
         if (entry.name.equals(name)) {
            return entry;
         }
      }
      // A saved name can come back with `=` and `:` folded into spaces: the settings file cannot hold
      // those characters (spec §15.3.5), so the sanitiser replaces them before writing. Comparing the
      // folded forms keeps such a device selectable instead of silently falling back to the default.
      String key = fold(name);
      if (key.isEmpty()) {
         return null;
      }
      for (Entry entry : entriesFresh()) {
         if (fold(entry.name).equals(key)) {
            return entry;
         }
      }
      return null;
   }

   /** Lower-cased, with runs of whitespace, {@code =} and {@code :} collapsed to one space. */
   private static String fold(String name) {
      if (name == null) {
         return "";
      }
      StringBuilder out = new StringBuilder(name.length());
      boolean pendingSpace = false;
      for (int i = 0; i < name.length(); i++) {
         char ch = name.charAt(i);
         if (ch == ':' || ch == '=' || Character.isWhitespace(ch)) {
            pendingSpace = out.length() > 0;
            continue;
         }
         if (pendingSpace) {
            out.append(' ');
            pendingSpace = false;
         }
         out.append(Character.toLowerCase(ch));
      }
      return out.toString();
   }

   /**
    * Enumeration goes through the raw entry point, and only while a context exists: the ALC native
    * bindings are registered by {@code AL.create()} and are not safe to call after {@code
    * AL.destroy()}. During a switch the previous snapshot is reused instead.
    */
   private static List<Entry> entries() {
      long now = System.currentTimeMillis();
      synchronized (LIST_LOCK) {
         if (cachedEntries != null && now - cachedAt < 1500L) {
            return cachedEntries;
         }
         List<Entry> fresh = entriesFresh();
         if (fresh.isEmpty() && cachedEntries != null) {
            return cachedEntries;
         }
         cachedEntries = fresh;
         cachedAt = now;
         return fresh;
      }
   }

   /** A read that ignores the cache: a device that was just plugged in must be selectable. */
   private static List<Entry> entriesFresh() {
      ByteBuffer buffer;
      synchronized (ALC_LOCK) {
         if (!AL.isCreated()) {
            return cachedEntries == null ? new ArrayList<Entry>() : cachedEntries;
         }
         buffer = rawString(0L, ALC_ALL_DEVICES_SPECIFIER);
      }
      List<Entry> out = new ArrayList<Entry>();
      if (buffer == null) {
         return out;
      }
      byte[] all = toBytes(buffer);
      LinkedHashSet<String> seen = new LinkedHashSet<String>();
      int start = 0;
      for (int i = 0; i <= all.length; i++) {
         if (i == all.length || all[i] == 0) {
            if (i > start) {
               byte[] raw = Arrays.copyOfRange(all, start, i);
               String name = new String(raw, ANSI);
               // OpenAL Soft lists each endpoint once per backend it can reach, so the same
               // physical device shows up under both mmdevapi and dsound.
               if (seen.add(name)) {
                  out.add(new Entry(name, raw));
               }
            }
            start = i + 1;
         }
      }
      return out;
   }

   private static final class Entry {
      final String name;
      final byte[] raw;

      Entry(String name, byte[] raw) {
         this.name = name;
         this.raw = raw;
      }
   }

   // ------------------------------------------------------------------ raw ALC

   private static ByteBuffer rawString(long device, int param) {
      try {
         if (getString == null) {
            getString = ALC10.class.getDeclaredMethod("nalcGetString", long.class, int.class);
            getString.setAccessible(true);
         }
         return (ByteBuffer) getString.invoke(null, device, param);
      } catch (Throwable t) {
         if (!rawUnavailable) {
            rawUnavailable = true;
            DeviceState.log("nalcGetString unavailable: " + t);
         }
         return null;
      }
   }

   private static long rawOpen(byte[] name) {
      try {
         if (openDevice == null) {
            openDevice = ALC10.class.getDeclaredMethod("nalcOpenDevice", long.class);
            openDevice.setAccessible(true);
         }
         ByteBuffer buffer = BufferUtils.createByteBuffer(name.length + 1);
         buffer.put(name).put((byte) 0);
         buffer.flip();
         long address = MemoryUtil.getAddress(buffer);
         return ((Long) openDevice.invoke(null, address)).longValue();
      } catch (Throwable t) {
         DeviceState.log("nalcOpenDevice failed: " + t);
         return 0L;
      }
   }

   /** NULL name: whatever endpoint Windows uses right now. */
   private static long rawOpenDefault() {
      try {
         if (openDevice == null) {
            openDevice = ALC10.class.getDeclaredMethod("nalcOpenDevice", long.class);
            openDevice.setAccessible(true);
         }
         return ((Long) openDevice.invoke(null, 0L)).longValue();
      } catch (Throwable t) {
         DeviceState.log("nalcOpenDevice(NULL) failed: " + t);
         return 0L;
      }
   }

   private static long rawCreateContext(long device) {
      try {
         if (createContext == null) {
            createContext = ALC10.class.getDeclaredMethod("nalcCreateContext", long.class, long.class);
            createContext.setAccessible(true);
         }
         return ((Long) createContext.invoke(null, device, 0L)).longValue();
      } catch (Throwable t) {
         DeviceState.log("nalcCreateContext failed: " + t);
         return 0L;
      }
   }

   private static boolean rawMakeContextCurrent(long context) {
      try {
         if (makeContextCurrent == null) {
            makeContextCurrent = ALC10.class.getDeclaredMethod("nalcMakeContextCurrent", long.class);
            makeContextCurrent.setAccessible(true);
         }
         Object result = makeContextCurrent.invoke(null, context);
         return result instanceof Integer && ((Integer) result).intValue() != 0;
      } catch (Throwable t) {
         DeviceState.log("nalcMakeContextCurrent failed: " + t);
         return false;
      }
   }

   private static void rawDestroyContext(long context) {
      try {
         if (destroyContext == null) {
            destroyContext = ALC10.class.getDeclaredMethod("nalcDestroyContext", long.class);
            destroyContext.setAccessible(true);
         }
         destroyContext.invoke(null, context);
      } catch (Throwable t) {
         DeviceState.log("nalcDestroyContext failed: " + t);
      }
   }

   private static void rawClose(long device) {
      try {
         if (closeDevice == null) {
            closeDevice = ALC10.class.getDeclaredMethod("nalcCloseDevice", long.class);
            closeDevice.setAccessible(true);
         }
         closeDevice.invoke(null, device);
      } catch (Throwable t) {
         DeviceState.log("nalcCloseDevice failed: " + t);
      }
   }

   private static int rawError(long device) {
      try {
         if (getError == null) {
            getError = ALC10.class.getDeclaredMethod("nalcGetError", long.class);
            getError.setAccessible(true);
         }
         Object value = getError.invoke(null, device);
         return value instanceof Integer ? ((Integer) value).intValue() : -1;
      } catch (Throwable t) {
         return -1;
      }
   }

   private static void clearError(long device) {
      for (int i = 0; i < 8; i++) {
         if (rawError(device) == 0) {
            return;
         }
      }
   }

   private static byte[] toBytes(ByteBuffer buffer) {
      ByteBuffer copy = buffer.duplicate();
      byte[] bytes = new byte[copy.remaining()];
      copy.get(bytes);
      return bytes;
   }

   private static Charset ansiCharset() {
      try {
         String name = System.getProperty("sun.jnu.encoding");
         if (name != null && !name.trim().isEmpty()) {
            return Charset.forName(name);
         }
      } catch (Throwable ignored) {
      }
      try {
         return Charset.defaultCharset();
      } catch (Throwable ignored) {
         return Charset.forName("UTF-8");
      }
   }
}
