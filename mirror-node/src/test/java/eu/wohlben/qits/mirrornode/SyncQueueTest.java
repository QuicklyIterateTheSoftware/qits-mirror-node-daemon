package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SyncQueueTest {

  static final Repo REPO = new Repo("r1", "p", "repo");

  @Test
  void aBurstDuringASyncCostsExactlyOneMoreSync() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger();
    AtomicInteger concurrent = new AtomicInteger();
    AtomicInteger maxConcurrent = new AtomicInteger();
    SyncQueue queue =
        new SyncQueue(
            pool,
            repo -> {
              maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
              if (runs.incrementAndGet() == 1) {
                firstStarted.countDown();
                release.await();
              }
              concurrent.decrementAndGet();
            });
    queue.request(REPO);
    assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
    for (int i = 0; i < 10; i++) {
      queue.request(REPO);
    }
    release.countDown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (queue.busy(REPO) && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertFalse(queue.busy(REPO));
    assertEquals(2, runs.get(), "one in flight, one pending, the burst folded into it");
    assertEquals(1, maxConcurrent.get(), "never two syncs of one repository at once");
    pool.shutdownNow();
  }

  /** qits-3726: two passes asking for the same repositories before any sync started. */
  @Test
  void aRequestForASyncOnlyQueuedIsThatSync() {
    List<Runnable> queued = new ArrayList<>();
    AtomicInteger syncs = new AtomicInteger();
    AtomicInteger removals = new AtomicInteger();
    SyncQueue queue =
        new SyncQueue(
            queued::add, repo -> syncs.incrementAndGet(), repo -> removals.incrementAndGet());
    Repo gone = new Repo("r2", "p", "gone");
    for (int pass = 0; pass < 2; pass++) {
      queue.request(REPO);
      queue.remove(gone);
    }
    assertEquals(2, queued.size(), "one job per mirror, the second pass folded into it");
    queued.forEach(Runnable::run);
    assertEquals(1, syncs.get(), "the repository is synced once");
    assertEquals(1, removals.get(), "the mirror is removed once");
    assertFalse(queue.busy(REPO));
    assertFalse(queue.busy(gone));
  }

  @Test
  void aRemovalAskedWhileTheSameRemovalRunsIsFoldedIntoIt() throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger removals = new AtomicInteger();
    SyncQueue queue =
        new SyncQueue(
            pool,
            repo -> {},
            repo -> {
              removals.incrementAndGet();
              started.countDown();
              release.await();
            });
    queue.remove(REPO);
    assertTrue(started.await(5, TimeUnit.SECONDS));
    queue.remove(REPO);
    release.countDown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (queue.busy(REPO) && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertFalse(queue.busy(REPO));
    assertEquals(1, removals.get(), "a removal running leaves nothing for a second one to remove");
    pool.shutdownNow();
  }
}
