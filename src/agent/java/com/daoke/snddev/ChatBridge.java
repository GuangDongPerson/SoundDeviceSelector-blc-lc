package com.daoke.snddev;

import com.bridger.compat.chat.ChatCommand;
import com.bridger.compat.chat.ChatRouter;
import com.bridger.compat.chat.Routers;

/**
 * The only class in the jar that mentions {@code com.bridger.compat.chat}.
 *
 * <p>Kept separate on purpose (spec 15.5.2): if the chat plugin is missing, loading this class fails
 * with {@code NoClassDefFoundError} and the caller catches it — the rest of the plugin, including the
 * saved-device reload, keeps running. Putting these imports on {@link SoundService} would take the
 * whole plugin down with the chat feature.
 *
 * <p>The three outcomes are distinct because the caller retries differently: no router is a timing
 * problem (chat-commands may attach a moment later), a taken name is permanent until the other
 * plugin goes away. Collapsing both into {@code false} made the service re-register every 2.5 s
 * forever, which is a conflict warning every 2.5 s in the router's log.
 */
final class ChatBridge {
   /** Registered under our owner id. */
   static final int REGISTERED = 1;
   /** No router in this JVM: chat-commands is not loaded (yet). */
   static final int NO_ROUTER = 0;
   /** Another plugin owns {@code /snd}; retrying cannot fix that. */
   static final int NAME_TAKEN = -1;

   private ChatBridge() {
   }

   static int register(DeviceBackend backend, Lang lang) {
      ChatRouter router = Routers.find();
      if (router == null) {
         return NO_ROUTER;
      }
      ChatCommand command = new SoundDeviceCommand(backend, lang);
      if (!router.register("sound-device", command)) {
         PluginLog.warn("chat: /snd is already registered by another plugin");
         return NAME_TAKEN;
      }
      PluginLog.info("chat: /snd registered");
      return REGISTERED;
   }
}
