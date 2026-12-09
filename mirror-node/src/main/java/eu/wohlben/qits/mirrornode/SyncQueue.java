package eu.wohlben.qits.mirrornode;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Coalesces sync requests per repository: <b>one in flight and at most one pending</b>. A burst of
 * pushes to one repository (a release's tag, its bump commit, a branch deletion) costs at most two
 * fetches, and the second one starts after the first ends, so it sees every push the burst made —
 * nothing asked for during a fetch is lost to it.
 *
 * <p>The pending sync runs on the thread that ran the first, so one repository never has two git
 * processes writing its mirror; the executor's width is the bound across repositories (two, the
 * ticket's).
 *
 * <p><b>A removal is one more kind of job in the same slot</b> (qits-3020): a repository the listing
 * no longer names waits for the clone or fetch of it that is running, and a clone asked for after
 * the removal runs after it. The latest request wins the pending place, because it was asked with
 * the newest listing. Slots are keyed by the mirror's directory ({@link Repo#relativePath()}), not
 * the repository id, because the directory is what two jobs must not write at once: a repository
 * deleted and created again under the same name has a new id and the same directory.
 */
final class SyncQueue {

  /** What one sync does; failures are its own to report. */
  @FunctionalInterface
  interface Action {
    void sync(Repo repo) throws InterruptedException;
  }

  private final Executor executor;
  private final Action action;
  private final Action removal;
  private final Map<String, Slot> slots = new HashMap<>();

  private static final class Slot {
    Repo repo;
    boolean remove;
    boolean pending;
  }

  /** A queue that only syncs. */
  SyncQueue(Executor executor, Action action) {
    this(executor, action, repo -> {});
  }

  SyncQueue(Executor executor, Action action, Action removal) {
    this.executor = executor;
    this.action = action;
    this.removal = removal;
  }

  /** Ask for a sync of {@code repo}: started now, or folded into the one after the running one. */
  void request(Repo repo) {
    enqueue(repo, false);
  }

  /** Ask for the mirror of {@code repo} to be removed, after whatever job of it is running. */
  void remove(Repo repo) {
    enqueue(repo, true);
  }

  private void enqueue(Repo repo, boolean remove) {
    String key = repo.relativePath();
    synchronized (slots) {
      Slot slot = slots.get(key);
      if (slot != null) {
        slot.repo = repo;
        slot.remove = remove;
        slot.pending = true;
        return;
      }
      slot = new Slot();
      slot.repo = repo;
      slot.remove = remove;
      slots.put(key, slot);
    }
    executor.execute(() -> drain(key));
  }

  /** Whether a job on this repository's mirror is running or waiting. */
  boolean busy(Repo repo) {
    synchronized (slots) {
      return slots.containsKey(repo.relativePath());
    }
  }

  private void drain(String key) {
    while (true) {
      Repo repo;
      boolean remove;
      synchronized (slots) {
        Slot slot = slots.get(key);
        repo = slot.repo;
        remove = slot.remove;
      }
      try {
        (remove ? removal : action).sync(repo);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        synchronized (slots) {
          slots.remove(key);
        }
        return;
      } catch (RuntimeException bug) {
        // The action reports its own failures; a slot left behind here would block the repository
        // for good, so whatever escaped it still ends this sync.
      }
      synchronized (slots) {
        Slot slot = slots.get(key);
        if (!slot.pending) {
          slots.remove(key);
          return;
        }
        slot.pending = false;
      }
    }
  }
}
