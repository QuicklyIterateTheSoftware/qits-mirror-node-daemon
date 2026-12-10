package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * The bare mirrors on the state volume, {@code <dataDir>/<projectId>/<name>.git}, and the two git
 * operations that write them: a {@code clone --mirror} for one the node does not hold yet, and a
 * {@code fetch --prune '+refs/*:refs/*'} for one it does (qits-ci-daemon's {@code MirrorWorktree}
 * keeps the same shape of cache under {@code /cache/git}).
 *
 * <p><b>A mirror is held only once its clone finished.</b> The clone lands in a hidden sibling
 * ({@code .<name>.git.clone}) and is renamed into place, so a clone cut off by a restart or a stall
 * is never served or fetched into as though it were whole; {@link #sweep()} removes those leftovers at
 * start. A restart therefore resumes rather than starting over: every finished mirror is fetched.
 *
 * <p><b>The bearer reaches git only as an environment value scoped to githost</b> — {@code
 * http.<githostUrl>/.extraHeader} through {@code GIT_CONFIG_COUNT}, never {@code -c} (an argv is
 * readable in {@code /proc}) and never the repository's config (a mirror's config is on a volume
 * that outlives the token). The url fetched from is spelled on every fetch rather than read from
 * {@code remote.origin.url}, so a changed {@code QITS_MIRROR_NODE_GITHOST_URL} is followed without
 * rewriting any config, and the header's scope always matches it.
 *
 * <p>Callers serialize per repository ({@link SyncQueue}); two repositories sync side by side.
 */
final class MirrorStore {

  private static final Logger LOG = Logger.getLogger(MirrorStore.class);

  private static final String CLONE_SUFFIX = ".git.clone";

  private final Path dataDir;
  private final String githostUrl;
  private final GitRunner git;
  private final TokenSource bearer;

  MirrorStore(Path dataDir, String githostUrl, GitRunner git, TokenSource bearer) {
    this.dataDir = dataDir;
    this.githostUrl = githostUrl;
    this.git = git;
    this.bearer = bearer;
  }

  Path dataDir() {
    return dataDir;
  }

  Path path(Repo repo) {
    return dataDir.resolve(repo.projectId()).resolve(repo.name() + ".git");
  }

  /** Whether a finished mirror of this repository is on disk. */
  boolean held(Repo repo) {
    return Files.isRegularFile(path(repo).resolve("HEAD"));
  }

  /** Where githost serves this repository: the project-scoped address, under the id. */
  String upstream(Repo repo) {
    return githostUrl + "/" + repo.projectId() + "/" + repo.name();
  }

  /**
   * Brings the mirror up to githost: a clone when it is not held, a fetch when it is.
   *
   * @throws SyncFailed when git failed; the mirror is then as it was before
   */
  void sync(Repo repo) throws SyncFailed, InterruptedException {
    if (held(repo)) {
      fetch(repo);
    } else {
      cloneMirror(repo);
    }
  }

  private void fetch(Repo repo) throws SyncFailed, InterruptedException {
    GitRunner.Result result =
        git.run(
            List.of(
                "-C",
                path(repo).toString(),
                "fetch",
                "--prune",
                "--quiet",
                upstream(repo),
                "+refs/*:refs/*"),
            auth(),
            null);
    if (!result.ok()) {
      throw new SyncFailed(
          "fetch of " + repo.label() + " failed after " + millis(result) + " ms (exit "
              + result.exitCode() + "): " + result.lastLine());
    }
    LOG.infof("fetched %s in %d ms", repo.label(), millis(result));
  }

  private void cloneMirror(Repo repo) throws SyncFailed, InterruptedException {
    Path target = path(repo);
    Path partial = target.resolveSibling("." + repo.name() + CLONE_SUFFIX);
    try {
      Files.createDirectories(target.getParent());
      deleteTree(partial);
    } catch (IOException e) {
      throw new SyncFailed("cannot prepare " + partial + ": " + e.getMessage());
    }
    GitRunner.Result result =
        git.run(
            List.of("clone", "--mirror", "--quiet", upstream(repo), partial.toString()), auth(), null);
    if (!result.ok()) {
      try {
        deleteTree(partial);
      } catch (IOException ignored) {
        // The next attempt, or the next start's sweep, removes it.
      }
      throw new SyncFailed(
          "clone of " + repo.label() + " failed after " + millis(result) + " ms (exit "
              + result.exitCode() + "): " + result.lastLine());
    }
    repack(repo, partial);
    try {
      try {
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException sameDirectoryAlways) {
        Files.move(partial, target);
      }
    } catch (IOException e) {
      throw new SyncFailed("cannot move the clone of " + repo.label() + " into place: " + e);
    }
    LOG.infof("cloned %s in %d ms", repo.label(), millis(result));
  }

  /**
   * A fresh clone is one pack with no bitmap; githost writes none (qits-3009). One {@code repack -a
   * -d -b} gives the mirror the bitmap every later clone from it reads, on one thread so the 512 MiB
   * container is not asked for a pack window per core. Not fatal: an unrepacked mirror serves the
   * same bytes, only slower, and git's own auto-gc repacks it later.
   */
  private void repack(Repo repo, Path mirror) throws InterruptedException {
    GitRunner.Result result =
        git.run(
            List.of(
                "-C",
                mirror.toString(),
                "-c",
                "pack.threads=1",
                "repack",
                "-a",
                "-d",
                "-b",
                "-q"),
            Map.of(),
            null);
    if (!result.ok()) {
      LOG.warnf(
          "repack of %s failed after %d ms (exit %d), serving it as cloned: %s",
          repo.label(), millis(result), result.exitCode(), result.lastLine());
    }
  }

  /** The bearer as git reads it: one config entry, from the environment, for githost only. */
  private Map<String, String> auth() throws SyncFailed, InterruptedException {
    String token;
    try {
      token = bearer.token();
    } catch (IOException e) {
      throw new SyncFailed("no token for githost: " + e.getMessage());
    }
    return Map.of(
        "GIT_CONFIG_COUNT", "1",
        "GIT_CONFIG_KEY_0", "http." + githostUrl + "/.extraHeader",
        "GIT_CONFIG_VALUE_0", "Authorization: Bearer " + token);
  }

  /**
   * Every finished-or-not mirror directory on disk, {@code <projectId>/<name>.git}, as the two
   * segments it was made from. Hidden entries (an unfinished clone) are the sweep's, and anything
   * that is not one plain segment was never made by this store, so neither is answered.
   */
  List<Repo> onDisk() {
    List<Repo> found = new java.util.ArrayList<>();
    if (!Files.isDirectory(dataDir)) {
      return found;
    }
    try (DirectoryStream<Path> projects = Files.newDirectoryStream(dataDir, Files::isDirectory)) {
      for (Path project : projects) {
        String projectId = project.getFileName().toString();
        if (!Repo.segment(projectId)) {
          continue;
        }
        try (DirectoryStream<Path> mirrors =
            Files.newDirectoryStream(project, p -> Files.isDirectory(p))) {
          for (Path mirror : mirrors) {
            String dir = mirror.getFileName().toString();
            if (!dir.endsWith(".git")) {
              continue;
            }
            String name = dir.substring(0, dir.length() - 4);
            if (Repo.segment(name) && !name.endsWith(".git")) {
              found.add(new Repo("on-disk:" + projectId + "/" + name, projectId, name));
            }
          }
        }
      }
    } catch (IOException e) {
      LOG.warnf("could not list the mirrors under %s: %s", dataDir, e.getMessage());
    }
    return found;
  }

  /**
   * Removes the mirror of a repository the listing no longer names, and its project's directory
   * when that leaves it empty. The caller serializes it with the repository's syncs ({@link
   * SyncQueue}), so no clone or fetch is writing it meanwhile.
   */
  void remove(Repo repo) {
    Path mirror = path(repo);
    if (!Files.exists(mirror)) {
      // Removed already: nothing to do and nothing to report.
      return;
    }
    try {
      deleteTree(mirror);
    } catch (IOException e) {
      LOG.warnf("could not remove the mirror of %s: %s", repo.label(), e.getMessage());
      return;
    }
    LOG.infof(
        "removed the mirror of project %s repository %s, which the listing no longer names",
        repo.projectId(), repo.name());
    try {
      Files.deleteIfExists(mirror.getParent());
    } catch (java.nio.file.DirectoryNotEmptyException stillHolds) {
      // The project still has other mirrors, or a clone under way.
    } catch (IOException e) {
      LOG.warnf(
          "could not remove the empty project directory %s: %s", repo.projectId(), e.getMessage());
    }
  }

  /** Removes the clones a previous process left unfinished. */
  void sweep() {
    if (!Files.isDirectory(dataDir)) {
      return;
    }
    try (DirectoryStream<Path> projects = Files.newDirectoryStream(dataDir, Files::isDirectory)) {
      for (Path project : projects) {
        try (DirectoryStream<Path> partials =
            Files.newDirectoryStream(project, "." + "*" + CLONE_SUFFIX)) {
          for (Path partial : partials) {
            LOG.infof("removing the unfinished clone %s", dataDir.relativize(partial));
            deleteTree(partial);
          }
        }
      }
    } catch (IOException e) {
      LOG.warnf("could not sweep unfinished clones under %s: %s", dataDir, e.getMessage());
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static long millis(GitRunner.Result result) {
    return result.took().toMillis();
  }

  /** A clone or fetch git refused; the message is the log line. */
  static final class SyncFailed extends Exception {
    SyncFailed(String message) {
      super(message, null, false, false);
    }
  }
}
