package eu.wohlben.qits.mirrornode;

import java.util.function.Supplier;

/**
 * The mirror's readiness doors, one per kind and one for the whole: {@code /ready/git}, {@code
 * /ready/images} and {@code /ready}.
 *
 * <p><b>Per kind, because the runner routes per kind</b> (qits-3005). It points the node's leases
 * at the git mirror on {@code /ready/git} alone, and buildkitd's mirror list names the image cache
 * whatever its health (BuildKit falls through a dead mirror by itself) — so an image cache that is
 * not ready must never take the git routing down with it, nor the other way round. {@code /ready}
 * is every enabled kind, which is what the image's {@code HEALTHCHECK} ({@link Probe}) and so
 * Docker's health report: the container is healthy when everything it was started to do works. A
 * kind that is off is not ready on its own door, so a runner asking {@code /ready/git} of an
 * images-only mirror routes nothing to it.
 *
 * <p>With both kinds on, git's reason is the one {@code /ready} names first: the initial sync of a
 * whole estate is the long wait, and the reason an operator wants to read.
 *
 * <p>Served by whichever listener the mirror has: the git listener while git is on, as {@code
 * /ready} always was, and the image listener otherwise.
 */
final class Readiness {

  /** One kind's state: null when ready, the reason when not. */
  @FunctionalInterface
  interface Kind {
    String notReadyBecause();
  }

  /** A door's answer: the status and the plain-text body. */
  record Answer(int status, String body) {}

  private final boolean git;
  private final Kind gitKind;
  private final boolean images;
  private final Kind imagesKind;

  Readiness(boolean git, Kind gitKind, boolean images, Kind imagesKind) {
    this.git = git;
    this.gitKind = gitKind;
    this.images = images;
    this.imagesKind = imagesKind;
  }

  /** A git-only mirror, as before qits-3005. */
  static Readiness gitOnly(Supplier<Boolean> ready, Supplier<String> notReadyBecause) {
    return new Readiness(true, fromPair(ready, notReadyBecause), false, () -> "off");
  }

  /** {@link MirrorNode}'s pair as one {@link Kind}, never ready with a null reason in between. */
  static Kind fromPair(Supplier<Boolean> ready, Supplier<String> notReadyBecause) {
    return () -> {
      if (ready.get()) {
        return null;
      }
      String reason = notReadyBecause.get();
      return reason == null ? "not ready yet" : reason;
    };
  }

  /** Whether {@code path} is one of the doors this class answers. */
  static boolean handles(String path) {
    return "/ready".equals(path) || "/ready/git".equals(path) || "/ready/images".equals(path);
  }

  /** The answer for one of {@link #handles}' paths. */
  Answer answer(String path) {
    return switch (path) {
      case "/ready/git" -> one(git, gitKind, "the git mirror is off");
      case "/ready/images" -> one(images, imagesKind, "the image cache is off");
      default -> whole();
    };
  }

  private Answer whole() {
    StringBuilder reasons = new StringBuilder();
    // The kind is named only when there are two: a git-only mirror answers exactly as it always
    // did.
    boolean both = git && images;
    if (git) {
      append(reasons, both ? "git" : null, gitKind.notReadyBecause());
    }
    if (images) {
      append(reasons, both ? "images" : null, imagesKind.notReadyBecause());
    }
    return reasons.isEmpty()
        ? new Answer(200, "ready\n")
        : new Answer(503, "not ready: " + reasons + "\n");
  }

  private static void append(StringBuilder reasons, String kind, String reason) {
    if (reason == null) {
      return;
    }
    if (!reasons.isEmpty()) {
      reasons.append("; ");
    }
    if (kind != null) {
      reasons.append(kind).append(": ");
    }
    reasons.append(reason);
  }

  private static Answer one(boolean on, Kind kind, String off) {
    if (!on) {
      return new Answer(503, "not ready: " + off + "\n");
    }
    String reason = kind.notReadyBecause();
    return reason == null
        ? new Answer(200, "ready\n")
        : new Answer(503, "not ready: " + reason + "\n");
  }
}
