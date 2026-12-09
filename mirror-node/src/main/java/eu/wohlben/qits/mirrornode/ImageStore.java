package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The image cache's disk: blobs and manifests, content-addressed, under {@code
 * <dir>/blobs/sha256/<hex>} — a manifest with a sidecar {@code <hex>.type} holding the media type
 * it was answered with, a blob without one. One file per digest whichever upstream it came from and
 * whichever name asked for it: a digest names its bytes, so a base layer the registry and the image
 * mirror both serve is held once.
 *
 * <p><b>Nothing is held that was not verified.</b> A fill writes to {@code <dir>/tmp/} while its
 * caller hashes, and {@link Fill#commit} renames it into place only when the sha256 is the digest
 * asked for; anything else is deleted. So a held file is always exactly the bytes its name
 * promises, and serving it needs no upstream at all. {@code tmp/} is swept at start: a fill the
 * process died in is simply not held.
 *
 * <p><b>One fill per digest.</b> {@link #begin} hands the first caller the {@link Fill} and every
 * concurrent caller the leader's {@link Fill#done} to wait on, so a hundred builds asking for one
 * layer cross the node's tunnel once.
 *
 * <p><b>Eviction is least-recently-read</b>, run after each commit, over {@code maxBytes}. The
 * index is in memory, rebuilt at start from the files' mtimes, which {@link #read} moves forward
 * (best effort) so the order survives a restart; in memory the order is a counter, never a clock,
 * so two reads in one millisecond still keep theirs. A digest being served ({@link #pin}) or filled
 * is never evicted — deleting an open file is harmless on Linux, but the next request would miss
 * for no reason, and a serve that pinned before checking must find what it checked.
 *
 * <p><b>The inventory sync removes what neither upstream holds any more</b> (qits-3020, {@link
 * #remove}), under the same rule: never a pinned or filling digest, and never one whose file was
 * put in place or read at or after the moment the inventory reads began.
 */
final class ImageStore {

  private static final Logger LOG = Logger.getLogger(ImageStore.class);

  /** A sha256 digest's hex, the only file name a held entry ever has. */
  static final Pattern HEX = Pattern.compile("[a-f0-9]{64}");

  private static final String TYPE_SUFFIX = ".type";

  private final Path dir;
  private final Path blobs;
  private final Path tmp;
  private final long maxBytes;

  /** Guards {@link #index}, {@link #pins}, {@link #fills}, {@link #total} and {@link #clock}. */
  private final Object lock = new Object();

  private final Map<String, Entry> index = new HashMap<>();
  private final Map<String, Integer> pins = new HashMap<>();
  private final Map<String, CompletableFuture<Outcome>> fills = new HashMap<>();
  private long total;
  private long clock;

  /** One held digest: its size on disk (the sidecar included) and when it was last read. */
  private static final class Entry {
    final long size;
    long lastRead;

    Entry(long size, long lastRead) {
      this.size = size;
      this.lastRead = lastRead;
    }
  }

  /**
   * How a fill ended, for the callers that waited on it: held, or the status they answer instead —
   * the upstream's own on a refusal, so a follower falls through to the next mirror exactly as the
   * leader's client does.
   */
  record Outcome(boolean held, int status, String reason) {
    static final Outcome HELD = new Outcome(true, 200, null);
  }

  /** What a held digest is served with. */
  record Held(Path file, long size, String mediaType) {}

  private ImageStore(Path dir, long maxBytes) {
    this.dir = dir;
    this.blobs = dir.resolve("blobs").resolve("sha256");
    this.tmp = dir.resolve("tmp");
    this.maxBytes = maxBytes;
  }

  /** The store at {@code dir}: directories made, {@code tmp/} swept, the index read from disk. */
  static ImageStore open(Path dir, long maxBytes) throws IOException {
    ImageStore store = new ImageStore(dir, maxBytes);
    Files.createDirectories(store.blobs);
    Files.createDirectories(store.tmp);
    try (DirectoryStream<Path> stale = Files.newDirectoryStream(store.tmp)) {
      for (Path file : stale) {
        Files.deleteIfExists(file);
      }
    }
    store.rebuild();
    return store;
  }

  private void rebuild() throws IOException {
    record Found(String hex, long size, long mtime) {}
    List<Found> found = new ArrayList<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(blobs)) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        if (name.endsWith(TYPE_SUFFIX)) {
          String owner = name.substring(0, name.length() - TYPE_SUFFIX.length());
          if (!Files.exists(blobs.resolve(owner))) {
            Files.deleteIfExists(file);
          }
          continue;
        }
        if (!HEX.matcher(name).matches()) {
          continue;
        }
        long size = Files.size(file);
        Path type = blobs.resolve(name + TYPE_SUFFIX);
        if (Files.exists(type)) {
          size += Files.size(type);
        }
        found.add(new Found(name, size, Files.getLastModifiedTime(file).toMillis()));
      }
    }
    found.sort(Comparator.comparingLong(Found::mtime));
    synchronized (lock) {
      for (Found entry : found) {
        index.put(entry.hex(), new Entry(entry.size(), ++clock));
        total += entry.size();
      }
    }
    LOG.infof("the image cache holds %d entries, %d bytes, in %s", found.size(), total, dir);
  }

  Path dir() {
    return dir;
  }

  /** The bytes held, sidecars included. */
  long totalBytes() {
    synchronized (lock) {
      return total;
    }
  }

  /** Whether a file can be made in the store right now: {@code /ready/images}' second half. */
  boolean writable() {
    try {
      Path probe = Files.createTempFile(tmp, "ready-", ".probe");
      Files.delete(probe);
      return true;
    } catch (IOException | UncheckedIOException e) {
      return false;
    }
  }

  /**
   * Keeps {@code hex} from eviction until {@link #unpin}; pin first, then {@link #held}, so what
   * was found is still there when it is sent.
   */
  void pin(String hex) {
    synchronized (lock) {
      pins.merge(hex, 1, Integer::sum);
    }
  }

  void unpin(String hex) {
    synchronized (lock) {
      pins.computeIfPresent(hex, (key, count) -> count == 1 ? null : count - 1);
    }
  }

  /** The held entry, or empty: nothing is read from disk for a digest the index does not name. */
  Optional<Held> held(String hex) {
    synchronized (lock) {
      if (!index.containsKey(hex)) {
        return Optional.empty();
      }
    }
    Path file = blobs.resolve(hex);
    try {
      long size = Files.size(file);
      Path type = blobs.resolve(hex + TYPE_SUFFIX);
      String mediaType =
          Files.exists(type) ? Files.readString(type, StandardCharsets.UTF_8).strip() : null;
      return Optional.of(new Held(file, size, mediaType));
    } catch (IOException gone) {
      // Removed under us (an operator, a volume reset): forget it, and the request fills again.
      forget(hex);
      return Optional.empty();
    }
  }

  /** Marks {@code hex} read now: moved to the back of the eviction order. */
  void read(String hex) {
    synchronized (lock) {
      Entry entry = index.get(hex);
      if (entry == null) {
        return;
      }
      entry.lastRead = ++clock;
    }
    try {
      Files.setLastModifiedTime(
          blobs.resolve(hex), FileTime.fromMillis(System.currentTimeMillis()));
    } catch (IOException ignored) {
      // Only the order after a restart depends on it.
    }
  }

  /**
   * The start of a fill: either {@code fill}, when this caller leads it, or {@code running}, the
   * leader's outcome to wait for. Exactly one of the two is set.
   */
  record Begun(Fill fill, CompletableFuture<Outcome> running) {}

  /** The fill of {@code hex}, led by this caller or already running. */
  Begun begin(String hex) throws IOException {
    synchronized (lock) {
      CompletableFuture<Outcome> running = fills.get(hex);
      if (running != null) {
        return new Begun(null, running);
      }
      fills.put(hex, new CompletableFuture<>());
    }
    try {
      return new Begun(new Fill(hex, Files.createTempFile(tmp, hex + "-", ".fill")), null);
    } catch (IOException e) {
      finish(hex, new Outcome(false, 502, "the cache cannot write: " + e.getMessage()));
      throw e;
    }
  }

  private void finish(String hex, Outcome outcome) {
    CompletableFuture<Outcome> done;
    synchronized (lock) {
      done = fills.remove(hex);
    }
    if (done != null) {
      done.complete(outcome);
    }
  }

  private void forget(String hex) {
    synchronized (lock) {
      Entry entry = index.remove(hex);
      if (entry != null) {
        total -= entry.size;
      }
    }
  }

  /** What {@link #remove} did. */
  enum Removal {
    /** The file and its media type are gone. */
    DELETED,
    /** Being served or filled right now: kept. */
    BUSY,
    /** Put in place or read at or after the cut-off: kept. */
    YOUNG,
    /** Not held (any more). */
    GONE,
    /** The file could not be deleted: kept, and logged. */
    FAILED
  }

  /** Every digest's hex held right now. */
  List<String> heldDigests() {
    synchronized (lock) {
      return new ArrayList<>(index.keySet());
    }
  }

  /**
   * Deletes {@code hex} unless it is pinned, being filled, or its file's mtime — the moment it was
   * put in place, moved forward by every {@link #read} — is at or after {@code writtenBefore} (epoch
   * millis). Under the lock, as eviction deletes: a request that pins after this finds it whole or
   * not at all.
   */
  Removal remove(String hex, long writtenBefore) {
    synchronized (lock) {
      Entry entry = index.get(hex);
      if (entry == null) {
        return Removal.GONE;
      }
      if (pins.containsKey(hex) || fills.containsKey(hex)) {
        return Removal.BUSY;
      }
      Path file = blobs.resolve(hex);
      try {
        if (Files.getLastModifiedTime(file).toMillis() >= writtenBefore) {
          return Removal.YOUNG;
        }
        Files.deleteIfExists(file);
        Files.deleteIfExists(blobs.resolve(hex + TYPE_SUFFIX));
      } catch (java.nio.file.NoSuchFileException gone) {
        index.remove(hex);
        total -= entry.size;
        return Removal.GONE;
      } catch (IOException e) {
        LOG.warnf("the image cache could not remove sha256:%s: %s", hex, e.getMessage());
        return Removal.FAILED;
      }
      index.remove(hex);
      total -= entry.size;
      return Removal.DELETED;
    }
  }

  /** Evicts least-recently-read entries, never a pinned or filling one, until under the cap. */
  void evict() {
    List<String> victims = new ArrayList<>();
    synchronized (lock) {
      if (total <= maxBytes) {
        return;
      }
      List<Map.Entry<String, Entry>> order = new ArrayList<>(index.entrySet());
      order.sort(Comparator.comparingLong(e -> e.getValue().lastRead));
      for (Map.Entry<String, Entry> candidate : order) {
        if (total <= maxBytes) {
          break;
        }
        String hex = candidate.getKey();
        if (pins.containsKey(hex) || fills.containsKey(hex)) {
          continue;
        }
        index.remove(hex);
        total -= candidate.getValue().size;
        victims.add(hex);
        // Deleted under the lock: a request that pins after this must not find the file half gone.
        try {
          Files.deleteIfExists(blobs.resolve(hex));
          Files.deleteIfExists(blobs.resolve(hex + TYPE_SUFFIX));
        } catch (IOException e) {
          LOG.warnf("the image cache could not evict sha256:%s: %s", hex, e.getMessage());
        }
      }
    }
    if (!victims.isEmpty()) {
      LOG.infof(
          "evicted %d least-recently-read entries; the image cache holds %d of %d bytes",
          victims.size(), totalBytes(), maxBytes);
    }
  }

  /**
   * One fill in progress: a temp file in {@code tmp/} its leader writes while hashing, then either
   * {@link #commit}ted under its digest or {@link #abandon}ed. Exactly one of the two ends it, and
   * either completes {@link #done} for the callers that waited.
   */
  final class Fill {
    final String hex;
    final Path temp;

    private Fill(String hex, Path temp) {
      this.hex = hex;
      this.temp = temp;
    }

    /**
     * Moves the verified temp file into place, the media type beside it when it is a manifest, and
     * runs eviction. The caller has checked the digest; this class trusts it.
     */
    void commit(String mediaType) throws IOException {
      try {
        long size = Files.size(temp);
        if (mediaType != null) {
          Path type = blobs.resolve(hex + TYPE_SUFFIX);
          Files.writeString(type, mediaType, StandardCharsets.UTF_8);
          size += Files.size(type);
        }
        // The moment it is put in place: what the inventory sync's cut-off reads (qits-3020).
        Files.setLastModifiedTime(temp, FileTime.fromMillis(System.currentTimeMillis()));
        Files.move(temp, blobs.resolve(hex), StandardCopyOption.ATOMIC_MOVE);
        synchronized (lock) {
          Entry previous = index.put(hex, new Entry(size, ++clock));
          total += size - (previous == null ? 0 : previous.size);
        }
      } catch (IOException e) {
        Files.deleteIfExists(temp);
        finish(hex, new Outcome(false, 502, "the cache cannot store it: " + e.getMessage()));
        throw e;
      }
      finish(hex, Outcome.HELD);
      evict();
    }

    /** Deletes the temp file; the waiting callers answer {@code status}. */
    void abandon(int status, String reason) {
      try {
        Files.deleteIfExists(temp);
      } catch (IOException e) {
        LOG.warnf("the image cache could not delete %s: %s", temp, e.getMessage());
      }
      finish(hex, new Outcome(false, status, reason));
    }
  }
}
