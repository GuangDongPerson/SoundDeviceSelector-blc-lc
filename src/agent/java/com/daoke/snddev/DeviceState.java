package com.daoke.snddev;

/**
 * Shared state between the bootstrap-loaded plugin and {@code DeviceLibrary}, which is defined into
 * the game's own class loader.
 *
 * <p>The two live in different loaders, so they cannot share a field by importing each other's
 * helpers: the library can see this class (bootstrap is its parent), but this class must never touch
 * a paulscode or LWJGL type directly. Strings and booleans only — that is the whole contract.
 */
public final class DeviceState {
   /** Selected device name, or {@code null} for "follow the system default". */
   private static volatile String device;
   /** Last device the library actually opened; diagnostics and the "current" marker. */
   private static volatile String opened;
   /** Set by the library when the requested device could not be opened. Consumed by the service. */
   private static volatile String openError;
   /** {@code DeviceLibrary}, defined into the game loader on first use. */
   private static volatile Class<?> library;
   private static volatile boolean audioReady;
   private static volatile boolean autoFollow = true;

   private DeviceState() {
   }

   public static String device() {
      return device;
   }

   public static void setDevice(String name) {
      device = name;
   }

   public static String opened() {
      return opened;
   }

   public static boolean audioReady() {
      return audioReady;
   }

   public static void setAudioReady(boolean ready) {
      audioReady = ready;
   }

   public static Class<?> library() {
      return library;
   }

   public static void setLibrary(Class<?> type) {
      library = type;
   }

   public static boolean autoFollow() {
      return autoFollow;
   }

   public static void setAutoFollow(boolean value) {
      autoFollow = value;
   }

   /** Called from the library after a successful raw open. */
   public static void noteOpened(String name) {
      opened = name;
      openError = null;
      audioReady = true;
   }

   /** Called from the library when the requested endpoint is gone or refuses to open. */
   public static void noteOpenError(String name) {
      openError = name;
      opened = null;
   }

   /** @return the device name that failed since the last call, or {@code null} */
   public static String takeOpenError() {
      String value = openError;
      openError = null;
      return value;
   }

   public static void log(String message) {
      PluginLog.info("[library] " + message);
   }
}
