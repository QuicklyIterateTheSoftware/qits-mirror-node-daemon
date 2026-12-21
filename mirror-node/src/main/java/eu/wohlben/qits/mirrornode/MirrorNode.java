package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * The mirror's state and every decision about it: which repositories it holds ({@link Catalog}),
 * when each is synced ({@link SyncQueue} over {@link MirrorStore}), and whether it is ready.
 *
 * <p><b>Fresh by push, never by timer.</b> Five things start syncs and nothing else does:
 *
 * <ul>
 *   <li>the start ({@link #start()}): the listing is read and every repository not held yet is
 *       cloned, so the long clones begin before the stream is up;
 *   <li><b>every (re)connect of the event stream</b> ({@link #connected()}), the first one
 *       included: the listing is read again and every repository synced — cloned when not held,
 *       fetched when held — because the stream never replays and whatever was pushed while it was
 *       down arrives no other way;
 *   <li>a githost event ({@link #frame}): that one repository is fetched, coalesced;
 *   <li>an event about a repository the listing does not know: the listing is read again and every
 *       repository not held yet is cloned — a repository created since the last reading;
 *   <li>a repository lifecycle event ({@link RepoEvent#lifecycle()}: archived, restored, renamed,
 *       deleted): the listing is read again, every name not held is cloned and every mirror the
 *       listing no longer names is removed. An archived repository is never pushed to, so its new
 *       {@code archived_<name>} would otherwise be cloned only at the next restart.
 * </ul>
 *
 * <p>Each repository's syncs go through {@link SyncQueue}, so these passes never run one
 * repository's git twice at once: a pass asked for while another is reading the listing folds into
 * one more after it, and a sync asked of a repository whose sync is only queued is that sync.
 *
 * <p><b>A repository deleted on githost is removed on the next whole listing</b> (qits-3020).
 * githost does send {@code RepositoryDeleted} now, but a node may be offline when it happens, so
 * the listing stays the authority and the event only makes it be read: after every reading, each mirror on disk the listing does not name is
 * removed — but only where {@link Catalog#removable} says the listing was read in full, and through
 * {@link SyncQueue}, so the removal waits for a clone or fetch of that mirror that is running. A
 * listing that fails removes nothing: it is read again until it answers whole.
 *
 * <p><b>Ready means "whole and current"</b>: every repository of the first full listing is held,
 * <em>and</em> the stream is connected. A mirror missing one repository answers 404 for it, and a
 * workspace on this node clones every repository through it — so an incomplete mirror stays
 * unready, the runner leaves the node's {@code gitconfig} empty and workspaces keep going to
 * githost. A clone that fails is retried after 30 s, doubling to 5 min. A disconnected stream is
 * unready too: without it the mirror may lag a push by any amount, and a workspace would fetch an
 * origin older than githost's.
 */
final class MirrorNode implements EventFollower.Listener {

  private static final Logger LOG = Logger.getLogger(MirrorNode.class);

  static final Duration FIRST_RETRY = Duration.ofSeconds(30);
  static final Duration MAX_RETRY = Duration.ofMinutes(5);

  /** How long a failed listing waits before it is read again. */
  static final Duration LISTING_RETRY = Duration.ofSeconds(15);

  /** What reads the listing; {@link ProjectsDirectory} in the binary. */
  @FunctionalInterface
  interface Listing {
    Catalog list() throws IOException, InterruptedException;
  }

  private final Listing listing;
  private final MirrorStore store;
  private final SyncQueue queue;
  private final ExecutorService syncs;
  private final ScheduledExecutorService timers;
  private final Duration firstRetry;
  private final Duration maxRetry;
  private final Duration listingRetry;

  private volatile Catalog catalog;
  private volatile boolean initialSyncDone;
  private volatile boolean streamConnected;
  private final long startedNanos = System.nanoTime();
  private final Map<String, Duration> retryAfter = new ConcurrentHashMap<>();

  /** One listing pass in flight, at most one more pending; {@code fullPending} widens the next. */
  private final Object refreshLock = new Object();

  private boolean refreshing;
  private boolean refreshPending;
  private boolean fullPending;

  MirrorNode(
      Listing listing,
      MirrorStore store,
      int parallelism,
      Duration firstRetry,
      Duration maxRetry,
      Duration listingRetry) {
    this.listing = listing;
    this.store = store;
    this.firstRetry = firstRetry;
    this.maxRetry = maxRetry;
    this.listingRetry = listingRetry;
    this.syncs =
        Executors.newFixedThreadPool(
            parallelism,
            r -> Thread.ofPlatform().daemon().name("qits-mirror-node-sync").unstarted(r));
    this.timers =
        Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("qits-mirror-node-timers").unstarted(r));
    this.queue = new SyncQueue(syncs, this::syncOne, this::removeOne);
  }

  /**
   * The start: unfinished clones swept, the listing read, every repository not held yet cloned and
   * every mirror the listing no longer names removed. The held ones are fetched by the stream's
   * first connect ({@link #connected()}), which comes right after and has to fetch every repository
   * anyway, because a fetch that began before the stream connected may miss a push made meanwhile.
   * Fetching them here as well ran every fetch twice at each start (qits-3726).
   */
  void start() {
    store.sweep();
    refresh(false);
  }

  void stop() {
    timers.shutdownNow();
    syncs.shutdownNow();
  }

  boolean ready() {
    return initialSyncDone && streamConnected;
  }

  /** Why {@link #ready()} is false, for the 503's body; null when ready. */
  String notReadyBecause() {
    if (!initialSyncDone) {
      Catalog known = catalog;
      if (known == null) {
        return "the repository listing has not been read yet";
      }
      long held = known.all().stream().filter(store::held).count();
      return "initial sync: " + held + " of " + known.size() + " repositories held";
    }
    return streamConnected ? null : "the event stream is not connected";
  }

  /**
   * The mirror directory a request for {@code /git/<project>/<name>} is served from, relative to the
   * data directory — empty when the listing does not name that repository or the node does not hold
   * it yet.
   */
  Optional<String> servable(String project, String name) {
    Catalog known = catalog;
    if (known == null) {
      return Optional.empty();
    }
    return known.byAddress(project, name).filter(store::held).map(Repo::relativePath);
  }

  @Override
  public void connected() {
    streamConnected = true;
    // The stream has no replay: whatever was pushed while it was down is caught only here.
    refresh(true);
  }

  @Override
  public void disconnected() {
    streamConnected = false;
  }

  @Override
  public void frame(String data) {
    RepoEvent.of(data).ifPresent(this::onEvent);
  }

  void onEvent(RepoEvent event) {
    if (event.lifecycle()) {
      // A name changed or a repository went: what the old name resolves to is not the question, the
      // listing is. It clones the names not held and drops the mirrors it no longer names.
      LOG.infof("%s for %s; reading the listing again", event.name(), event.label());
      refresh(false);
      return;
    }
    Catalog known = catalog;
    Optional<Repo> repo = known == null ? Optional.empty() : known.resolve(event);
    if (repo.isPresent()) {
      queue.request(repo.get());
      return;
    }
    LOG.infof(
        "%s for %s, which the listing does not name; reading the listing again",
        event.name(), event.label());
    refresh(false);
  }

  /**
   * Reads the listing and asks for syncs: of every repository ({@code all}), or of those not held
   * yet. Coalesced like a sync: one reading at a time, and the requests made meanwhile folded into
   * one more after it.
   */
  void refresh(boolean all) {
    synchronized (refreshLock) {
      if (refreshing) {
        refreshPending = true;
        fullPending |= all;
        return;
      }
      refreshing = true;
    }
    Thread.ofPlatform().daemon().name("qits-mirror-node-listing").start(() -> refreshLoop(all));
  }

  private void refreshLoop(boolean firstAll) {
    boolean all = firstAll;
    while (true) {
      try {
        Catalog fresh = readListing();
        catalog = fresh;
        int asked = 0;
        for (Repo repo : fresh.all()) {
          if (all || !store.held(repo)) {
            queue.request(repo);
            asked++;
          }
        }
        LOG.infof(
            "the listing names %d repositories; %d %s",
            fresh.size(), asked, all ? "to sync" : "not held yet, to clone");
        removeUnlisted(fresh);
        checkInitialSync();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        synchronized (refreshLock) {
          refreshing = false;
        }
        return;
      }
      synchronized (refreshLock) {
        if (!refreshPending) {
          refreshing = false;
          return;
        }
        refreshPending = false;
        all = fullPending;
        fullPending = false;
      }
    }
  }

  /** The listing, read until it answers: without it there is nothing to mirror. */
  private Catalog readListing() throws InterruptedException {
    while (true) {
      try {
        return listing.list();
      } catch (IOException e) {
        LOG.warnf(
            "the repository listing could not be read (%s); trying again in %d s",
            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
            listingRetry.toSeconds());
        Thread.sleep(listingRetry.toMillis());
      }
    }
  }

  /** Asks for the removal of every mirror on disk this whole listing no longer names. */
  private void removeUnlisted(Catalog fresh) {
    for (Repo mirror : store.onDisk()) {
      if (fresh.removable(mirror.projectId(), mirror.name())) {
        queue.remove(mirror);
      }
    }
  }

  /**
   * One removal, on a sync thread, after any job of that mirror ended. Asked again of the newest
   * listing, because one read since may name the repository again.
   */
  private void removeOne(Repo mirror) {
    Catalog known = catalog;
    if (known != null && known.removable(mirror.projectId(), mirror.name())) {
      store.remove(mirror);
    }
  }

  /** One repository's sync, on a sync thread; a failed clone is retried with a backoff. */
  private void syncOne(Repo repo) throws InterruptedException {
    Catalog known = catalog;
    if (known != null
        && !known
            .byId(repo.repoId())
            .map(Repo::relativePath)
            .equals(Optional.of(repo.relativePath()))) {
      // Asked of an older listing: the repository is gone or renamed since, and a sync now would
      // only clone back what a removal just dropped.
      return;
    }
    try {
      store.sync(repo);
      retryAfter.remove(repo.repoId());
    } catch (MirrorStore.SyncFailed failed) {
      LOG.warn(failed.getMessage());
      if (!store.held(repo)) {
        scheduleRetry(repo);
      }
    }
    checkInitialSync();
  }

  private void scheduleRetry(Repo repo) {
    Duration delay =
        retryAfter.merge(
            repo.repoId(),
            firstRetry,
            (previous, first) -> previous.multipliedBy(2).compareTo(maxRetry) > 0
                ? maxRetry
                : previous.multipliedBy(2));
    LOG.infof("cloning %s again in %d s", repo.label(), delay.toSeconds());
    try {
      timers.schedule(
          () -> {
            Catalog known = catalog;
            // Only while the listing still names it: a repository deleted since is not retried.
            if (known != null && known.byId(repo.repoId()).isPresent() && !store.held(repo)) {
              queue.request(repo);
            }
          },
          delay.toMillis(),
          TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException stopping) {
      // The node is stopping.
    }
  }

  private void checkInitialSync() {
    if (initialSyncDone) {
      return;
    }
    Catalog known = catalog;
    if (known == null) {
      return;
    }
    for (Repo repo : known.all()) {
      if (!store.held(repo)) {
        return;
      }
    }
    synchronized (this) {
      if (initialSyncDone) {
        return;
      }
      initialSyncDone = true;
    }
    LOG.infof(
        "initial sync complete: %d repositories held after %d s",
        known.size(), Duration.ofNanos(System.nanoTime() - startedNanos).toSeconds());
  }
}
