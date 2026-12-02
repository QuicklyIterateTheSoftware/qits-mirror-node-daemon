package eu.wohlben.qits.mirrornode;

import java.util.regex.Pattern;

/**
 * One repository the projects listing names: its storage id, the id of its project and its name.
 * The mirror of it lives at {@code <dataDir>/<projectId>/<name>.git} and is cloned from {@code
 * <githost>/<projectId>/<name>} — the project-scoped address qits-workspace-daemon clones from, so a
 * workspace's {@code insteadOf} rewrite lands on the same two segments.
 *
 * <p>Both segments come from a network answer and become a path on disk, so the constructor refuses
 * anything but one plain path segment ({@link #SEGMENT}); {@link Catalog} skips a row that fails it
 * rather than failing the whole listing.
 */
record Repo(String repoId, String projectId, String name) {

  /**
   * One path segment: letters, digits, {@code . _ -}, never leading with a dot (so never {@code .}
   * or {@code ..}, and never a hidden directory the clone's temporary name could collide with).
   */
  static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}");

  Repo {
    if (repoId == null || repoId.isBlank()) {
      throw new IllegalArgumentException("a repository without an id");
    }
    if (!segment(projectId)) {
      throw new IllegalArgumentException("not a project segment: " + projectId);
    }
    if (!segment(name) || name.endsWith(".git")) {
      throw new IllegalArgumentException("not a repository name: " + name);
    }
  }

  static boolean segment(String value) {
    return value != null && SEGMENT.matcher(value).matches();
  }

  /** The mirror's directory below the data directory, {@code <projectId>/<name>.git}. */
  String relativePath() {
    return projectId + "/" + name + ".git";
  }

  /** How a log line names it. */
  String label() {
    return projectId + "/" + name;
  }
}
