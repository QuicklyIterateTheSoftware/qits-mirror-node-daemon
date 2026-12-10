package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3020: a repository deleted on githost is removed from disk after the next whole listing, and
 * only then. The git the node runs is a stand-in script, so a fetch can be held open while a removal
 * of the same mirror is asked for.
 */
@EnabledOnOs(OS.LINUX)
class MirrorRemovalTest {

  static final String PROJECT = "p1";
  static final String GONE_PROJECT = "p2";

  static final Repo ALPHA = new Repo("r-alpha", PROJECT, "alpha");
  static final Repo BETA = new Repo("r-beta", PROJECT, "beta");
  static final Repo GAMMA = new Repo("r-gamma", GONE_PROJECT, "gamma");

  @TempDir Path temp;

  Path data;
  Path control;
  MirrorStore store;
  MirrorNode node;
  final AtomicReference<Catalog> answer = new AtomicReference<>();
  final AtomicInteger readings = new AtomicInteger();

  @BeforeEach
  void setUp() throws IOException {
    data = Files.createDirectories(temp.resolve("data"));
    control = Files.createDirectories(temp.resolve("control"));
    Path git = temp.resolve("git");
    // A fetch notes it started, waits while a "hold-<name>" file exists, and notes whether its
    // mirror was still whole when it ended.
    Files.writeString(
        git,
        """
        #!/bin/sh
        if [ "$3" = fetch ]; then
          name=$(basename "$2" .git)
          echo "$*" > "$CONTROL/args-$name"
          touch "$CONTROL/started-$name"
          while [ -e "$CONTROL/hold-$name" ]; do sleep 0.02; done
          if [ -f "$2/HEAD" ]; then touch "$CONTROL/intact-$name"; fi
        fi
        exit 0
        """);
    Files.setPosixFilePermissions(git, PosixFilePermissions.fromString("rwx------"));
    GitRunner runner =
        new GitRunner(
            git.toString(),
            Map.of("PATH", System.getenv("PATH"), "CONTROL", control.toString()),
            Duration.ofSeconds(30));
    store = new MirrorStore(data, "http://githost.invalid/git", runner, () -> "token");
    for (Repo repo : List.of(ALPHA, BETA, GAMMA)) {
      held(repo);
    }
  }

  @AfterEach
  void tearDown() {
    if (node != null) {
      node.stop();
    }
  }

  void held(Repo repo) throws IOException {
    Path mirror = Files.createDirectories(store.path(repo));
    Files.writeString(mirror.resolve("HEAD"), "ref: refs/heads/main\n");
  }

  void start(Catalog first) {
    answer.set(first);
    node =
        new MirrorNode(
            () -> {
              readings.incrementAndGet();
              Catalog catalog = answer.get();
              if (catalog == null) {
                throw new IOException("the listing is down");
              }
              return catalog;
            },
            store,
            2,
            Duration.ofMillis(100),
            Duration.ofMillis(200),
            Duration.ofMillis(50));
    node.start();
    // The stream's first connect fetches the held mirrors; the start only clones (qits-3726).
    node.connected();
  }

  static Catalog whole(List<Repo> repos, String... projects) {
    Map<String, Boolean> whole = new java.util.HashMap<>();
    for (String project : projects) {
      whole.put(project, true);
    }
    return new Catalog(repos, Map.of(), whole, true);
  }

  static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out");
      }
      Thread.sleep(20);
    }
  }

  @Test
  void aRepositoryTheWholeListingNoLongerNamesIsRemovedAndOneStillListedIsKept() throws Exception {
    start(whole(List.of(BETA), PROJECT));

    await(() -> !Files.exists(store.path(ALPHA)));
    await(() -> !Files.exists(store.path(GAMMA)));
    assertFalse(
        Files.exists(data.resolve(GONE_PROJECT)),
        "a project the whole projects listing no longer names goes with its last mirror");
    await(() -> Files.exists(control.resolve("intact-beta")));
    assertTrue(store.held(BETA), "a repository the listing still names is kept");
    assertTrue(
        Files.readString(control.resolve("args-beta")).contains(" fetch --prune "),
        "the fetch keeps --prune, so refs removed on githost are dropped");
  }

  @Test
  void aListingThatFailsRemovesNothing() throws Exception {
    start(null);

    await(() -> readings.get() >= 3);
    for (Repo repo : List.of(ALPHA, BETA, GAMMA)) {
      assertTrue(store.held(repo), repo.label() + " is kept while the listing cannot be read");
    }
  }

  @Test
  void aListingThatIsNotWholeRemovesNothingOfWhatItCouldNotVouchFor() throws Exception {
    // The projects listing skipped a row, and project p1's repository listing skipped one too.
    start(new Catalog(List.of(BETA), Map.of(), Map.of(PROJECT, false), false));

    await(() -> Files.exists(control.resolve("intact-beta")));
    Thread.sleep(300);
    assertTrue(store.held(ALPHA), "a partial project listing removes nothing of that project");
    assertTrue(store.held(GAMMA), "a partial projects listing removes no project it does not name");
  }

  @Test
  void aRemovalWaitsForTheFetchOfThatRepositoryThatIsRunning() throws Exception {
    Files.createFile(control.resolve("hold-alpha"));
    start(whole(List.of(ALPHA, BETA, GAMMA), PROJECT, GONE_PROJECT));
    await(() -> Files.exists(control.resolve("started-alpha")));

    // alpha is deleted on githost while its fetch is running; the next listing no longer names it.
    answer.set(whole(List.of(BETA, GAMMA), PROJECT, GONE_PROJECT));
    int before = readings.get();
    node.refresh(false);
    await(() -> readings.get() > before);
    Thread.sleep(300);
    assertTrue(store.held(ALPHA), "the removal waits behind the fetch");

    Files.delete(control.resolve("hold-alpha"));
    await(() -> !Files.exists(store.path(ALPHA)));
    assertTrue(
        Files.exists(control.resolve("intact-alpha")), "the fetch ended on a whole mirror");
    assertTrue(store.held(BETA));
    assertTrue(store.held(GAMMA));
  }
}
