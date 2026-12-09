package com.daoke.snddev;

import com.bridger.compat.chat.ChatCommand;
import com.bridger.compat.chat.ChatReply;

/**
 * {@code /snd} — list, choose, inspect.
 *
 * <p>No Minecraft type appears here on purpose (spec 15.5.4): the whole command can be driven from a
 * fake backend and a List-backed reply.
 */
public final class SoundDeviceCommand implements ChatCommand {
   private final DeviceBackend backend;
   private final Lang lang;

   public SoundDeviceCommand(DeviceBackend backend, Lang lang) {
      this.backend = backend;
      this.lang = lang;
   }

   @Override
   public String name() {
      return "snd";
   }

   @Override
   public String[] aliases() {
      return new String[] {"sound"};
   }

   @Override
   public boolean handle(String raw, String[] args, ChatReply reply) {
      backend.refresh();   // the launcher may have changed the selection a moment ago
      if (args.length == 0 || "list".equalsIgnoreCase(args[0])) {
         list(reply);
         return true;
      }
      if ("info".equalsIgnoreCase(args[0])) {
         info(reply);
         return true;
      }
      if ("reload".equalsIgnoreCase(args[0])) {
         reload(reply);
         return true;
      }
      if (args.length == 1 && isDigits(args[0])) {
         selectIndex(parse(args[0]), reply);
         return true;
      }
      selectName(join(args), reply);
      return true;
   }

   private void list(ChatReply reply) {
      String[] devices = backend.devices();
      if (devices == null) {
         reply.line(lang.t("chat.err.offline"));
         return;
      }
      String current = backend.current();
      reply.line(lang.t("chat.header"));
      reply.line(entry(1, lang.t("chat.follow"), current == null));
      for (int i = 0; i < devices.length; i++) {
         reply.line(entry(i + 2, devices[i], devices[i].equals(current)));
      }
      reply.line(lang.t("chat.usage"));
   }

   private String entry(int number, String label, boolean current) {
      return current
            ? lang.t("chat.entry.current", number, label)
            : lang.t("chat.entry", number, label);
   }

   private void info(ChatReply reply) {
      String[] devices = backend.devices();
      if (devices == null) {
         reply.line(lang.t("chat.err.offline"));
         return;
      }
      String current = backend.current();
      String systemDefault = backend.systemDefault();
      reply.line(lang.t("chat.info.header"));
      if (current == null) {
         reply.line(lang.t("chat.info.current",
               lang.t("chat.follow") + suffix(systemDefault)));
      } else {
         reply.line(lang.t("chat.info.current", current));
      }
      reply.line(lang.t("chat.info.system", orNone(systemDefault)));
      reply.line(lang.t("chat.info.count", devices.length));
      reply.line(lang.t("chat.info.auto", lang.t(backend.autoFollow() ? "chat.on" : "chat.off")));
      reply.line(lang.t("chat.info.backend", "OpenAL"));
   }

   private void reload(ChatReply reply) {
      String current = backend.current();
      choose(current, reply);
   }

   private void selectIndex(int index, ChatReply reply) {
      String[] devices = backend.devices();
      if (devices == null) {
         reply.line(lang.t("chat.err.offline"));
         return;
      }
      if (index == 1) {
         choose(null, reply);
         return;
      }
      if (index < 1 || index > devices.length + 1) {
         reply.line(lang.t("chat.err.index", index, devices.length + 1));
         return;
      }
      choose(devices[index - 2], reply);
   }

   private void selectName(String name, ChatReply reply) {
      String[] devices = backend.devices();
      if (devices == null) {
         reply.line(lang.t("chat.err.offline"));
         return;
      }
      String needle = name.trim();
      if (needle.isEmpty()) {
         list(reply);
         return;
      }
      if (isFollow(needle)) {
         choose(null, reply);
         return;
      }
      String exact = null;
      for (String device : devices) {
         if (device.equalsIgnoreCase(needle)) {
            exact = device;
            break;
         }
      }
      if (exact != null) {
         choose(exact, reply);
         return;
      }
      String lower = needle.toLowerCase(java.util.Locale.ROOT);
      StringBuilder matches = new StringBuilder();
      int count = 0;
      String only = null;
      for (int i = 0; i < devices.length; i++) {
         if (devices[i].toLowerCase(java.util.Locale.ROOT).contains(lower)) {
            count++;
            only = devices[i];
            if (matches.length() > 0) {
               matches.append(" / ");
            }
            matches.append(i + 2).append(". ").append(devices[i]);
         }
      }
      if (count == 1) {
         choose(only, reply);
      } else if (count > 1) {
         reply.line(lang.t("chat.err.ambiguous", needle, matches.toString()));
      } else {
         reply.line(lang.t("chat.err.name", needle));
      }
   }

   /**
    * Starts the switch and answers when it settles.
    *
    * <p>The backend returns before the device is open — that is the whole point of the split — so the
    * reply for a successful request comes from {@code observer}. Asking for what is already selected
    * is still worth doing: the command doubles as the manual resync, and the switch is cheap now.
    */
   private void choose(final String target, final ChatReply reply) {
      final String current = backend.current();
      final boolean same = target == null ? current == null : target.equals(current);
      boolean accepted = backend.select(target, new DeviceBackend.Observer() {
         @Override
         public void settled(boolean ok, String device, String failure) {
            if (!ok) {
               reply.line(lang.t("chat.err.open", label(failure == null ? device : failure),
                     label(backend.current())));
               return;
            }
            if (same) {
               reply.line(lang.t("chat.ok.same", label(current)));
            } else if (target == null) {
               reply.line(lang.t("chat.ok.follow", orNone(backend.systemDefault())));
            } else {
               reply.line(lang.t("chat.ok.device", target));
            }
         }
      });
      if (accepted) {
         return;
      }
      if (backend.busy()) {
         reply.line(lang.t("chat.err.busy"));
         return;
      }
      failed(reply);
   }

   private void failed(ChatReply reply) {
      String bad = backend.failure();
      if (bad == null) {
         reply.line(lang.t("chat.err.failed", "OpenAL"));
      } else {
         reply.line(lang.t("chat.err.open", bad, label(backend.current())));
      }
   }

   private boolean isFollow(String needle) {
      return "follow".equalsIgnoreCase(needle)
            || "system".equalsIgnoreCase(needle)
            || "default".equalsIgnoreCase(needle)
            || needle.equalsIgnoreCase(lang.t("chat.follow"));
   }

   private String label(String device) {
      return device == null ? lang.t("chat.follow") : device;
   }

   private String suffix(String systemDefault) {
      return systemDefault == null ? "" : lang.t("chat.follow.suffix", systemDefault);
   }

   private String orNone(String value) {
      return value == null || value.isEmpty() ? lang.t("chat.none") : value;
   }

   private static boolean isDigits(String text) {
      if (text.isEmpty()) {
         return false;
      }
      for (int i = 0; i < text.length(); i++) {
         if (!Character.isDigit(text.charAt(i))) {
            return false;
         }
      }
      return true;
   }

   private static int parse(String text) {
      try {
         return Integer.parseInt(text);
      } catch (NumberFormatException e) {
         return -1;
      }
   }

   private static String join(String[] args) {
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < args.length; i++) {
         if (i > 0) {
            out.append(' ');
         }
         out.append(args[i]);
      }
      return out.toString();
   }
}
