package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * <b>Drops what the platform GC removed</b> (qits-3020): at start and every {@code
 * QITS_MIRROR_NODE_INVENTORY_INTERVAL}, the node reads what its upstreams still hold and deletes
 * the cached copies of the rest. Pull, never push: a node that was offline while the GC ran catches
 * up on its first run after it starts, because the run compares with what is held now, not with
 * what was removed while it was away.
 *
 * <p><b>Only a complete inventory deletes.</b> Each inventory is read page by page to its end
 * ({@link Inventory}); any failure, any non-200 page (qits-artifacts answers 503 while its store is
 * still copied from the Java service) or a read that stops part way deletes nothing for that
 * inventory, and the run says why. Of what a complete one leaves out, only a file put in place
 * before the read began is a candidate — anything filled while the pages were read may be newer
 * than the page that would have named it — and a file being served or filled right now is skipped.
 *
 * <ul>
 *   <li><b>The registry part</b> ({@code <artifactsDir>/registry/<path>}, qits-artifacts' files):
 *       a file is deleted when qits-artifacts' files inventory names neither its path nor the path
 *       it is a checksum of ({@code .md5}, {@code .sha1}, {@code .sha256}, {@code .sha512}: derived
 *       upstream, never listed themselves).
 *   <li><b>The images</b> ({@link ImageStore}): one file per digest serves both qits-artifacts'
 *       registry and qits-mirror's image mirror, so a digest is deleted only when both digest
 *       inventories were read whole and neither names it.
 *   <li><b>The mirror part</b> ({@code <artifactsDir>/mirror/<path>}: Maven Central, npmjs and the
 *       Go proxy through qits-mirror) is never touched. qits-mirror evicts those by its own last
 *       access, which never sees a node's hits, and the files are immutable third-party bytes that
 *       are never wrong to serve (the owner's decision on qits-3020).
 * </ul>
 */
final class InventorySync {

  private static final Logger LOG = Logger.getLogger(InventorySync.class);

  /** qits-artifacts' stored files, as the URL paths a client reads. */
  static final String FILES = "/artifacts/api/inventory/files";

  /** qits-artifacts' OCI manifest and blob digests. */
  static final String ARTIFACTS_DIGESTS = "/artifacts/api/inventory/digests";

  /** qits-mirror's OCI manifest and blob digests. */
  static final String MIRROR_DIGESTS = "/mirror/api/inventory/digests";

  /** Six hours: often enough that a GC'd release leaves nodes within the day. */
  static final Duration DEFAULT_INTERVAL = Duration.ofHours(6);

  /** The checksums a maven client asks beside a file; qits-artifacts derives them, never lists them. */
  static final List<String> CHECKSUMS = List.of(".md5", ".sha1", ".sha256", ".sha512");

  /** The only part this sync reads; {@code mirror} is never touched. */
  static final String REGISTRY = "registry";

  /**
   * One part's run.
   *
   * @param reason why nothing was deleted, when the inventory was not complete; null when it was
   * @param kept held entries the inventory names
   * @param deleted held entries it did not name, now deleted
   * @param young entries it did not name, kept because they were put in place after the read began
   * @param busy entries it did not name, kept because they were being served or filled, or could
   *     not be deleted
   */
  record Outcome(String kind, String reason, int kept, int deleted, int young, int busy) {

    static Outcome incomplete(String kind, String reason) {
      return new Outcome(kind, reason, 0, 0, 0, 0);
    }

    boolean complete() {
      return reason == null;
    }

    /** The run's log line. */
    String summary() {
      if (!complete()) {
        return "inventory sync, " + kind + ": nothing deleted because " + reason;
      }
      return "inventory sync, "
          + kind
          + ": "
          + kept
          + " kept, "
          + deleted
          + " deleted, "
          + (young + busy)
          + " skipped ("
          + young
          + " written since the read began, "
          + busy
          + " in use)";
    }
  }

  private final Inventory inventory;
  private final ArtifactStore artifacts;
  private final String registryUrl;
  private final ImageStore images;
  private final String imageMirrorUrl;
  private final LongSupplier clock;

  private ScheduledExecutorService timer;

  /**
   * @param artifacts the artifacts part's store, null when that part is off
   * @param registryUrl qits-artifacts' origin
   * @param images the image cache, null when that part is off
   * @param imageMirrorUrl qits-mirror's origin; null when images is off
   * @param clock epoch millis, {@code System::currentTimeMillis} in the binary
   */
  InventorySync(
      Inventory inventory,
      ArtifactStore artifacts,
      String registryUrl,
      ImageStore images,
      String imageMirrorUrl,
      LongSupplier clock) {
    this.inventory = inventory;
    this.artifacts = artifacts;
    this.registryUrl = registryUrl;
    this.images = images;
    this.imageMirrorUrl = imageMirrorUrl;
    this.clock = clock;
  }

  /** Runs now, then every {@code interval} after the previous run ended, on a thread of its own. */
  synchronized void start(Duration interval) {
    if (timer != null) {
      return;
    }
    timer =
        Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("qits-mirror-node-inventory").unstarted(r));
    timer.scheduleWithFixedDelay(this::runLogged, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    LOG.infof("the inventory sync runs now and every %s", interval);
  }

  synchronized void stop() {
    if (timer != null) {
      timer.shutdownNow();
      timer = null;
    }
  }

  private void runLogged() {
    try {
      run();
    } catch (RuntimeException | Error e) {
      // A run that failed deleted at most what it had checked; the next one starts over.
      LOG.errorf(e, "inventory sync: the run failed");
    }
  }

  /** One run over every part that is on; each part's outcome is logged. */
  List<Outcome> run() {
    List<Outcome> outcomes = new ArrayList<>();
    if (artifacts != null) {
      outcomes.add(registry());
    }
    if (images != null) {
      outcomes.add(images());
    }
    for (Outcome outcome : outcomes) {
      if (outcome.complete()) {
        LOG.info(outcome.summary());
      } else {
        LOG.warn(outcome.summary());
      }
    }
    return outcomes;
  }

  /** The registry part against qits-artifacts' files inventory. */
  Outcome registry() {
    String kind = "registry files";
    long started = clock.getAsLong();
    Inventory.Read read = inventory.read(registryUrl + FILES, "paths");
    if (!(read instanceof Inventory.Complete complete)) {
      return Outcome.incomplete(kind, ((Inventory.Incomplete) read).reason());
    }
    Set<String> listed = complete.entries();
    List<String> held;
    try {
      held = heldFiles(artifacts.root().resolve(REGISTRY));
    } catch (IOException | RuntimeException e) {
      return Outcome.incomplete(kind, "the cache could not be listed (" + e.getMessage() + ")");
    }
    int kept = 0;
    int deleted = 0;
    int young = 0;
    int busy = 0;
    for (String path : held) {
      if (named(listed, path)) {
        kept++;
        continue;
      }
      ArtifactStore.Removal removal;
      try {
        removal = artifacts.remove(REGISTRY, path, started);
      } catch (IOException e) {
        LOG.warnf("inventory sync: registry%s could not be deleted (%s)", path, e.getMessage());
        busy++;
        continue;
      }
      switch (removal) {
        case DELETED -> {
          deleted++;
          LOG.debugf("inventory sync: deleted registry%s", path);
        }
        case YOUNG -> young++;
        case BUSY -> busy++;
        case GONE -> {}
      }
    }
    return new Outcome(kind, null, kept, deleted, young, busy);
  }

  /** Whether the inventory names {@code path}, or the file {@code path} is a checksum of. */
  static boolean named(Set<String> listed, String path) {
    if (listed.contains(path)) {
      return true;
    }
    for (String suffix : CHECKSUMS) {
      if (path.endsWith(suffix) && listed.contains(path.substring(0, path.length() - suffix.length()))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Every cached file under {@code part}, as the {@code /}-path it is stored under. Hidden files —
   * the temporaries of a fill in progress — are not cached files.
   */
  private static List<String> heldFiles(Path part) throws IOException {
    List<String> paths = new ArrayList<>();
    if (!Files.isDirectory(part)) {
      return paths;
    }
    try (Stream<Path> walk = Files.walk(part)) {
      walk.filter(Files::isRegularFile)
          .filter(file -> !file.getFileName().toString().startsWith("."))
          .forEach(
              file -> {
                StringBuilder path = new StringBuilder();
                for (Path segment : part.relativize(file)) {
                  path.append('/').append(segment);
                }
                paths.add(path.toString());
              });
    }
    return paths;
  }

  /** The image cache against both digest inventories. */
  Outcome images() {
    String kind = "images";
    long started = clock.getAsLong();
    Inventory.Read registry = inventory.read(registryUrl + ARTIFACTS_DIGESTS, "digests");
    if (!(registry instanceof Inventory.Complete fromRegistry)) {
      return Outcome.incomplete(
          kind, "qits-artifacts' digests: " + ((Inventory.Incomplete) registry).reason());
    }
    Inventory.Read mirror = inventory.read(imageMirrorUrl + MIRROR_DIGESTS, "digests");
    if (!(mirror instanceof Inventory.Complete fromMirror)) {
      return Outcome.incomplete(
          kind, "qits-mirror's digests: " + ((Inventory.Incomplete) mirror).reason());
    }
    int kept = 0;
    int deleted = 0;
    int young = 0;
    int busy = 0;
    for (String hex : images.heldDigests()) {
      String digest = "sha256:" + hex;
      if (fromRegistry.entries().contains(digest) || fromMirror.entries().contains(digest)) {
        kept++;
        continue;
      }
      switch (images.remove(hex, started)) {
        case DELETED -> {
          deleted++;
          LOG.debugf("inventory sync: deleted %s", digest);
        }
        case YOUNG -> young++;
        case BUSY, FAILED -> busy++;
        case GONE -> {}
      }
    }
    return new Outcome(kind, null, kept, deleted, young, busy);
  }
}
