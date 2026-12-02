package eu.wohlben.qits.mirrornode;

import java.io.IOException;

/** Where a bearer comes from: {@link Bearer} in the binary, a constant in the suite. */
interface TokenSource {

  /** A token that is not about to expire. */
  String token() throws IOException, InterruptedException;

  /** A door refused the last token; the next {@link #token()} must not answer it again. */
  default void invalidate() {}
}
