package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3726: the start and the stream's first connect, arriving together, fetch every repository
 * once — not once each — and remove a deleted repository's mirror once. A pass asked for while
 * another runs costs one more fetch only of the repositories whose fetch was already running.
 */
@EnabledOnOs(OS.LINUX)
class MirrorStartPassTest {

  static final String PROJECT = "p1";
  static final int HELD = 8;

  @TempDir Path temp;

  Path data;
  Path control;
  MirrorStore store;
  MirrorNode node;
  List<Repo> listed;
  Repo gone;
  final AtomicInteger readings = new AtomicInteger();

  @BeforeEach
  void setUp() throws IOException {
    data = Files.createDirectories(temp.resolve("data"));
    control = Files.createDirectories(temp.resolve("control"));
    Path git = temp.resolve("git");
    // A fetch appends its repository to the log, notes it started, and waits while "hold" exists.
    Files.writeString(
        git,
        """
        #!/bin/sh
        if [ "$3" = fetch ]; then
          name=$(basename "$2" .git)
          echo "$name" >> "$CONTROL/fetches"
          touch "$CONTROL/started-$name"
          while [ -e "$CONTROL/hold" ]; do sleep 0.02; done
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
    listed = new ArrayList<>();
    for (int i = 0; i < HELD; i++) {
      Repo repo = new Repo("r-" + i, PROJECT, "repo" + i);
      listed.add(repo);
      held(repo);
    }
    gone = new Repo("r-gone", PROJECT, "gone");
    held(gone);
    Catalog catalog = new Catalog(listed, Map.of(), Map.of(PROJECT, true), true);
    node =
        new MirrorNode(
            () -> {
              readings.incrementAndGet();
              return catalog;
            },
            store,
            2,
            Duration.ofMillis(100),
            Duration.ofMillis(200),
            Duration.ofMillis(50));
  }

  @AfterEach
  void tearDown() {
    node.stop();
  }

  void held(Repo repo) throws IOException {
    Path mirror = Files.createDirectories(store.path(repo));
    Files.writeString(mirror.resolve("HEAD"), "ref: refs/heads/main\n");
  }

  Map<String, Integer> fetches() throws IOException {
    Map<String, Integer> counts = new TreeMap<>();
    Path log = control.resolve("fetches");
    if (Files.exists(log)) {
      for (String name : Files.readAllLines(log)) {
        counts.merge(name, 1, Integer::sum);
      }
    }
    return counts;
  }

  int fetchCount() throws IOException {
    return fetches().values().stream().mapToInt(Integer::intValue).sum();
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

  static BooleanSupplier quietly(IoCondition condition) {
    return () -> {
      try {
        return condition.test();
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    };
  }

  @FunctionalInterface
  interface IoCondition {
    boolean test() throws IOException;
  }

  @Test
  void theStartAndTheFirstConnectTogetherFetchEveryRepositoryOnceAndRemoveOnce() throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    Thread starting =
        Thread.ofPlatform()
            .start(
                () -> {
                  awaitQuietly(go);
                  node.start();
                });
    Thread connecting =
        Thread.ofPlatform()
            .start(
                () -> {
                  awaitQuietly(go);
                  node.connected();
                });
    go.countDown();
    starting.join();
    connecting.join();

    await(quietly(() -> fetchCount() >= HELD));
    await(() -> !Files.exists(store.path(gone)));
    // Give a second pass, were there one, every chance to show.
    Thread.sleep(500);
    Map<String, Integer> once = new TreeMap<>();
    listed.forEach(repo -> once.put(repo.name(), 1));
    assertEquals(once, fetches(), "every repository fetched exactly once by the pair");
    assertFalse(Files.exists(store.path(gone)), "the deleted repository's mirror is removed");
    for (Repo repo : listed) {
      assertTrue(store.held(repo), repo.label() + " is kept");
    }
    assertTrue(readings.get() <= 2, "at most one listing per trigger: " + readings.get());
  }

  @Test
  void aPassAskedWhileOneRunsRefetchesOnlyTheRepositoriesWhoseFetchHadBegun() throws Exception {
    node.start();
    await(() -> readings.get() == 1);
    await(() -> !Files.exists(store.path(gone)));
    Thread.sleep(200);
    assertEquals(0, fetchCount(), "the start fetches nothing held; the first connect does");

    // The first connect's pass: two fetches run (the parallelism) and are held, the rest queued.
    Files.createFile(control.resolve("hold"));
    node.connected();
    await(quietly(() -> fetchCount() == 2));
    List<String> running = new ArrayList<>(fetches().keySet());

    // A reconnect meanwhile: its pass folds into the queued fetches.
    node.connected();
    await(() -> readings.get() == 3);
    Files.delete(control.resolve("hold"));

    await(quietly(() -> fetchCount() >= HELD + 2));
    Thread.sleep(500);
    Map<String, Integer> expected = new TreeMap<>();
    listed.forEach(repo -> expected.put(repo.name(), running.contains(repo.name()) ? 2 : 1));
    assertEquals(
        expected,
        fetches(),
        "one fetch each, and one follow-up only for the two that were running at the reconnect");
  }

  static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
