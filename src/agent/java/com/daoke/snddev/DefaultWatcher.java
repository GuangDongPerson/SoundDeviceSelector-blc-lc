package com.daoke.snddev;

/**
 * Confirms a default-endpoint change over two samples.
 *
 * <p>Windows moves the default role by role (console, multimedia, communications), so a single
 * sample taken mid-move can name an endpoint that is not the final answer. Two identical samples in
 * a row are, and that is cheap enough to act on.
 *
 * <p>Separate from the service so the confirmation rule can be driven with plain strings in a test —
 * the rest of that loop needs a live OpenAL context and a running client.
 */
public final class DefaultWatcher {
   private String accepted;
   private String candidate;

   /** Records the state the game is known to be on, without arming a change. */
   public void accept(String value) {
      accepted = value;
      candidate = null;
   }

   public String accepted() {
      return accepted;
   }

   /**
    * @return true when {@code sample} is a change that has now been seen twice in a row; that value
    *         becomes the accepted one
    */
   public boolean feed(String sample) {
      if (sample == null) {
         return false;
      }
      if (accepted == null) {
         accepted = sample;
         return false;
      }
      if (sample.equals(accepted)) {
         candidate = null;
         return false;
      }
      if (!sample.equals(candidate)) {
         candidate = sample;
         return false;
      }
      accepted = sample;
      candidate = null;
      return true;
   }
}
