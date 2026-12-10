package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The artifacts part's disk (qits-3004): {@code <root>/registry/<path>} and {@code
 * <root>/mirror/<path>}, exactly the upstream path, so an operator can find a cached file by its url.
 *
 * <p><b>A file is there only once it is whole.</b> A download lands in a hidden temporary file in
 * the target's own directory and is renamed into place atomically — the same file system, so the
 * rename cannot be a copy — and a reader sees either nothing or the whole file. Its {@code
 * Content-Type} is kept in a parallel tree, {@code <root>/.content-types/<part>/<path>}, written
 * before the file is renamed into place: a sidecar beside the file could collide with an upstream
 * file of that name, a parallel tree cannot.
 *
 * <p><b>A file being served or filled is pinned</b> ({@link #pin}), and the inventory sync's {@link
 * #remove} never deletes a pinned file, nor one put in place at or after the moment its inventory
 * read began (qits-3020): a file's mtime is the moment {@link #commit} put it in place.
 *
 * <p><b>The {@code mirror/} part is capped locally</b> (qits-3672): Maven Central, npmjs and the Go
 * proxy are never inventoried, and qits-mirror's own last-access eviction never sees a node's hits,
 * so following it would drop exactly the files this node reads most. Over {@code mirrorMaxBytes},
 * {@link #trimMirror} deletes the least recently read files down to {@link #LOW_WATER} of it, never
 * a pinned one. <b>Last read is the file's mtime</b>: {@link #read} moves it forward on a hit, at
 * most once per {@link #TOUCH_EVERY}. Not atime, which a {@code noatime}/{@code relatime} mount does
 * not keep; and not an in-memory index as {@link ImageStore} keeps, because this part holds hundreds
 * of thousands of small files where the image cache holds a few thousand digests — a walk per trim,
 * which runs only once the part is over its cap, costs less than holding every path for the life of
 * the process, and leaves nothing to rebuild or drift. Only {@code mirror/} is ever touched: in
 * {@code registry/} the mtime is the inventory sync's put-in-place cut-off.
 */
final class ArtifactStore {

  static final String TYPES = ".content-types";

  /** One cached file, for a hit. */
  record Hit(Path file, long size, String contentType) {}

  /** What {@link #remove} did. */
  enum Removal {
    /** The file and its content type are gone. */
    DELETED,
    /** Being served or filled right now: kept. */
    BUSY,
    /** Put in place at or after the cut-off: kept. */
    YOUNG,
    /** Not there (any more). */
    GONE
  }

  /** Where a trim stops: 90 % of the cap, so one fill past it does not start another walk. */
  static final double LOW_WATER = 0.9;

  /**
   * How stale a mirror file's mtime must be before a hit moves it: one {@code setLastModifiedTime}
   * per file per ten minutes at most, which is ample resolution for an order over gigabytes.
   */
  static final long TOUCH_EVERY = 10 * 60 * 1000L;

  static final String MIRROR = "mirror";

  private final Path root;
  private final long mirrorMaxBytes;
  private final LongSupplier clock;

  /**
   * The {@code mirror/} part's bytes as last walked plus every commit since: an estimate that only
   * decides when to walk, set exactly by each {@link #trimMirror}. -1 until the first walk.
   */
  private final AtomicLong mirrorBytes = new AtomicLong(-1);

  /** Guards {@link #pins}, and makes {@link #remove}'s check and delete one step. */
  private final Object lock = new Object();

  /** {@code <part><path>} of every file being served or filled, and how many times. */
  private final Map<String, Integer> pins = new HashMap<>();

  /** A store whose {@code mirror/} part is never trimmed, for the tests that do not ask. */
  ArtifactStore(Path root) {
    this(root, Long.MAX_VALUE, System::currentTimeMillis);
  }

  /**
   * @param mirrorMaxBytes the {@code mirror/} part's cap
   * @param clock epoch millis, {@code System::currentTimeMillis} in the binary
   */
  ArtifactStore(Path root, long mirrorMaxBytes, LongSupplier clock) {
    this.root = root.toAbsolutePath().normalize();
    this.mirrorMaxBytes = mirrorMaxBytes;
    this.clock = clock;
  }

  long mirrorMaxBytes() {
    return mirrorMaxBytes;
  }

  Path root() {
    return root;
  }

  /** Creates the part directories; the start fails on an IOException. */
  void prepare() throws IOException {
    for (String part : new String[] {"registry", "mirror", TYPES}) {
      Files.createDirectories(root.resolve(part));
    }
  }

  /**
   * Whether a file can be written here now: a probe file created and deleted, because {@link
   * Files#isWritable} answers for the mode bits, not for a read-only mount or a full disk.
   */
  boolean writable() {
    try {
      Path probe = Files.createTempFile(root, ".ready-", ".probe");
      Files.delete(probe);
      return true;
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /**
   * Where {@code path} (checked by {@link ArtifactPaths#refusal}, so made of plain segments) of
   * {@code part} lives. Normalised and checked again under the part's directory regardless.
   */
  Path file(String part, String path) throws IOException {
    return under(root.resolve(part), path);
  }

  private Path typeFile(String part, String path) throws IOException {
    return under(root.resolve(TYPES).resolve(part), path);
  }

  private static Path under(Path base, String path) throws IOException {
    Path file = base.resolve(path.substring(1)).normalize();
    if (!file.startsWith(base) || file.equals(base)) {
      throw new IOException("not a path under " + base + ": " + path);
    }
    return file;
  }

  /** The cached file, when it is there. */
  Optional<Hit> hit(String part, String path) {
    try {
      Path file = file(part, path);
      if (!Files.isRegularFile(file)) {
        return Optional.empty();
      }
      String type = null;
      Path typeFile = typeFile(part, path);
      if (Files.isRegularFile(typeFile)) {
        type = Files.readString(typeFile, StandardCharsets.UTF_8).strip();
      }
      return Optional.of(
          new Hit(file, Files.size(file), type == null || type.isEmpty() ? null : type));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  /**
   * Records a hit as a read: a {@code mirror/} file's mtime moves to now unless it is already
   * within {@link #TOUCH_EVERY}. Best effort — a failure only costs that file its place in the
   * order. {@code registry/} is left alone (its mtime is the inventory sync's cut-off).
   */
  void read(String part, Hit hit) {
    if (!MIRROR.equals(part)) {
      return;
    }
    try {
      long now = clock.getAsLong();
      if (Files.getLastModifiedTime(hit.file()).toMillis() < now - TOUCH_EVERY) {
        Files.setLastModifiedTime(hit.file(), FileTime.fromMillis(now));
      }
    } catch (IOException ignored) {
      // Removed meanwhile, or a read-only volume: readiness reports the latter.
    }
  }

  /** Keeps {@code path} of {@code part} from {@link #remove} until {@link #unpin}. */
  void pin(String part, String path) {
    synchronized (lock) {
      pins.merge(part + path, 1, Integer::sum);
    }
  }

  void unpin(String part, String path) {
    synchronized (lock) {
      pins.computeIfPresent(part + path, (key, count) -> count == 1 ? null : count - 1);
    }
  }

  /**
   * Deletes {@code path} of {@code part} and its content type, unless it is pinned or was put in
   * place at or after {@code writtenBefore} (epoch millis). The check and the delete are one step
   * under the pin lock, so a request that pins after this finds the file whole or not at all.
   */
  Removal remove(String part, String path, long writtenBefore) throws IOException {
    Path file = file(part, path);
    synchronized (lock) {
      if (pins.containsKey(part + path)) {
        return Removal.BUSY;
      }
      if (!Files.isRegularFile(file)) {
        return Removal.GONE;
      }
      if (Files.getLastModifiedTime(file).toMillis() >= writtenBefore) {
        return Removal.YOUNG;
      }
      Files.deleteIfExists(file);
      Files.deleteIfExists(typeFile(part, path));
      return Removal.DELETED;
    }
  }

  /** A hidden temporary file beside where {@code path} will live; the directories created. */
  Path temporary(String part, String path) throws IOException {
    Path file = file(part, path);
    Files.createDirectories(file.getParent());
    return file.resolveSibling("." + file.getFileName() + ".qits-tmp-" + UUID.randomUUID());
  }

  /** Puts a finished download in place: its content type first, then the file, both atomically. */
  void commit(String part, String path, Path temporary, String contentType) throws IOException {
    Path file = file(part, path);
    Path typeFile = typeFile(part, path);
    Files.createDirectories(typeFile.getParent());
    Path typeTemp =
        typeFile.resolveSibling("." + typeFile.getFileName() + ".qits-tmp-" + UUID.randomUUID());
    Files.writeString(typeTemp, contentType == null ? "" : contentType, StandardCharsets.UTF_8);
    move(typeTemp, typeFile);
    // The moment it is put in place, not its last write: what the inventory sync's cut-off reads.
    Files.setLastModifiedTime(temporary, FileTime.fromMillis(clock.getAsLong()));
    long size = MIRROR.equals(part) ? Files.size(temporary) : 0;
    move(temporary, file);
    if (size > 0) {
      mirrorBytes.getAndUpdate(bytes -> bytes < 0 ? bytes : bytes + size);
    }
  }

  /**
   * Whether the {@code mirror/} part is, by the estimate, over its cap: what decides that a commit
   * is worth a {@link #trimMirror}'s walk. False before the first walk, which runs at start anyway.
   */
  boolean mirrorOverCap() {
    return mirrorBytes.get() > mirrorMaxBytes;
  }

  /** What one {@link #trimMirror} found and did. */
  record Trim(long heldBefore, long heldAfter, int evicted, long evictedBytes, int busy) {}

  /**
   * Walks {@code mirror/}; when it holds more than the cap, deletes the least recently read files
   * (oldest mtime first) until it holds at most {@link #LOW_WATER} of it. A file pinned for a serve
   * or a fill is skipped, and so is one whose mtime moved since the walk (read or replaced
   * meanwhile); a fill in progress is a hidden temporary file, never counted or deleted. Each check
   * and delete is one step under the pin lock, as in {@link #remove}. Runs on one thread at a time
   * (the caller's single-flight); a commit meanwhile is counted again by the next walk.
   */
  Trim trimMirror() throws IOException {
    record Found(Path file, long size, long mtime) {}
    Path base = root.resolve(MIRROR);
    List<Found> found = new ArrayList<>();
    long[] held = {0};
    if (Files.isDirectory(base)) {
      Files.walkFileTree(
          base,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
              if (attributes.isRegularFile() && !temporaryName(file)) {
                found.add(
                    new Found(file, attributes.size(), attributes.lastModifiedTime().toMillis()));
                held[0] += attributes.size();
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
              // Deleted between listing and reading: simply not held.
              return FileVisitResult.CONTINUE;
            }
          });
    }
    long before = held[0];
    mirrorBytes.set(before);
    if (before <= mirrorMaxBytes) {
      return new Trim(before, before, 0, 0, 0);
    }
    long target = (long) (mirrorMaxBytes * LOW_WATER);
    found.sort(Comparator.comparingLong(Found::mtime));
    long now = before;
    int evicted = 0;
    long evictedBytes = 0;
    int busy = 0;
    for (Found candidate : found) {
      if (now <= target) {
        break;
      }
      String path = "/" + base.relativize(candidate.file()).toString();
      synchronized (lock) {
        if (pins.containsKey(MIRROR + path)) {
          busy++;
          continue;
        }
        try {
          if (Files.getLastModifiedTime(candidate.file()).toMillis() != candidate.mtime()) {
            continue;
          }
          Files.delete(candidate.file());
          Files.deleteIfExists(typeFile(MIRROR, path));
        } catch (NoSuchFileException gone) {
          // Removed meanwhile (an operator): no longer held either way.
        } catch (IOException e) {
          continue;
        }
      }
      now -= candidate.size();
      mirrorBytes.addAndGet(-candidate.size());
      evicted++;
      evictedBytes += candidate.size();
    }
    return new Trim(before, now, evicted, evictedBytes, busy);
  }

  /** A download in progress: {@link #temporary}'s hidden {@code .<name>.qits-tmp-<uuid>}. */
  private static boolean temporaryName(Path file) {
    String name = file.getFileName().toString();
    return name.startsWith(".") && name.contains(".qits-tmp-");
  }

  private static void move(Path from, Path to) throws IOException {
    try {
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.deleteIfExists(from);
      throw e;
    }
  }
}
