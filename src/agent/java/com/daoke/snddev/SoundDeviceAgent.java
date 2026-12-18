package com.daoke.snddev;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native-injection entry point ({@code static void agentmain(String)}).
 *
 * <p>No {@code runNative} / {@code transformBytes}: the payload only offers classes from a fixed
 * whitelist to plugin hooks, and paulscode is not on it. Everything this plugin needs is reachable at
 * runtime, so it does not ask for a hook slot either — one less contract to break when the agent is
 * updated.
 */
public final class SoundDeviceAgent {
   private static final AtomicBoolean STARTED = new AtomicBoolean(false);

   private SoundDeviceAgent() {
   }

   public static void agentmain(String args) {
      if (!STARTED.compareAndSet(false, true)) {
         return;
      }
      try {
         PluginPaths.ensure(PluginPaths.pluginDir());
         ConfigFile config = new ConfigFile(PluginPaths.configFile());
         config.refresh();
         SelectionStore selection = new SelectionStore(PluginPaths.selectionFile());
         selection.restore(config.snapshot());
         // The config path is the first thing to check when "the setting does nothing": spec §15.8.2
         // and the §15.2.3 acceptance line both read this same `config=` field.
         PluginLog.info("starting (java " + System.getProperty("java.version") + ", "
               + System.getProperty("os.name") + ", dir " + PluginPaths.pluginDir()
               + ", config=" + config.path() + ")");
         final Lang lang = Lang.load(PluginPaths.pluginDir());
         final SoundService service = new SoundService(config, selection);
         Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
               service.bootstrap(lang);
            }
         }, "sound-device-bootstrap");
         thread.setDaemon(true);
         thread.start();
      } catch (Throwable t) {
         PluginLog.error("startup failed", t);
      }
   }
}
