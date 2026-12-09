package com.daoke.snddev;

/**
 * What the chat command is allowed to know about audio.
 *
 * <p>Deliberately free of Minecraft and paulscode types: the command stays testable with a fake
 * backend, and the reflection lives behind this line.
 */
public interface DeviceBackend {
   /** Live OpenAL device names, or {@code null} when the audio system is not up. */
   String[] devices();

   /** Selected device, or {@code null} for "follow system". */
   String current();

   /** The endpoint Windows currently uses, or {@code null} when it cannot be read. */
   String systemDefault();

   boolean autoFollow();

   /**
    * Re-reads the settings file before answering.
    *
    * <p>The launcher writes that file, and the watcher thread already applies changes on its own
    * cadence — but a query has to be right <em>now</em>, not up to a second later (spec §15.3.2:
    * "the query path forces one disk read; polling only makes the engine catch up"). Never throws.
    */
   void refresh();

   /**
    * Starts a switch. {@code null} means "follow system".
    *
    * <p>Returns as soon as the request is accepted — the work happens off the calling thread, so the
    * answer arrives through {@code observer} instead of the return value. A {@code false} return
    * means nothing was started: either {@link #busy()} or {@link #failure()} explains why.
    *
    * @param observer called once, on the client thread, when the switch settles; may be null
    */
   boolean select(String deviceName, Observer observer);

   /** A switch is in flight, or the last {@link #select} was refused because one was. */
   boolean busy();

   /** Device name that made the last {@link #select} fail, or {@code null}. */
   String failure();

   /** Outcome of a switch. */
   interface Observer {
      /**
       * @param ok      the new device is live
       * @param device  what was asked for ({@code null} = follow the system)
       * @param failure the device that could not be opened, or {@code null}
       */
      void settled(boolean ok, String device, String failure);
   }
}
