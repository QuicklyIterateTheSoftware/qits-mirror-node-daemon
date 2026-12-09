package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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

  private final Path root;

  /** Guards {@link #pins}, and makes {@link #remove}'s check and delete one step. */
  private final Object lock = new Object();

  /** {@code <part><path>} of every file being served or filled, and how many times. */
  private final Map<String, Integer> pins = new HashMap<>();

  ArtifactStore(Path root) {
    this.root = root.toAbsolutePath().normalize();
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
    Files.setLastModifiedTime(temporary, FileTime.fromMillis(System.currentTimeMillis()));
    move(temporary, file);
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
