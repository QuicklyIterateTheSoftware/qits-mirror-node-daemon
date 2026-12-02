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
 */
final class SyncQueue {

  /** What one sync does; failures are its own to report. */
  @FunctionalInterface
  interface Action {
    void sync(Repo repo) throws InterruptedException;
  }

  private final Executor executor;
  private final Action action;
  private final Map<String, Slot> slots = new HashMap<>();

  private static final class Slot {
    Repo repo;
    boolean pending;
  }

  SyncQueue(Executor executor, Action action) {
    this.executor = executor;
    this.action = action;
  }

  /** Ask for a sync of {@code repo}: started now, or folded into the one after the running one. */
  void request(Repo repo) {
    synchronized (slots) {
      Slot slot = slots.get(repo.repoId());
      if (slot != null) {
        slot.repo = repo;
        slot.pending = true;
        return;
      }
      slot = new Slot();
      slot.repo = repo;
      slots.put(repo.repoId(), slot);
    }
    executor.execute(() -> drain(repo.repoId()));
  }

  /** Whether a sync of this repository is running or waiting. */
  boolean busy(String repoId) {
    synchronized (slots) {
      return slots.containsKey(repoId);
    }
  }

  private void drain(String repoId) {
    while (true) {
      Repo repo;
      synchronized (slots) {
        repo = slots.get(repoId).repo;
      }
      try {
        action.sync(repo);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        synchronized (slots) {
          slots.remove(repoId);
        }
        return;
      } catch (RuntimeException bug) {
        // The action reports its own failures; a slot left behind here would block the repository
        // for good, so whatever escaped it still ends this sync.
      }
      synchronized (slots) {
        Slot slot = slots.get(repoId);
        if (!slot.pending) {
          slots.remove(repoId);
          return;
        }
        slot.pending = false;
      }
    }
  }
}
