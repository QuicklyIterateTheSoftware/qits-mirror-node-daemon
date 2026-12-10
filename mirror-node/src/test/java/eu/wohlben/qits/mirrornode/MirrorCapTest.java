package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The artifacts part's {@code mirror/} cap (qits-3672): ordered by last read, never in use. */
class MirrorCapTest {

  static final long HOUR = 60 * 60 * 1000L;
  static final long NOW = 1_800_000_000_000L;

  @TempDir Path temp;

  final AtomicLong clock = new AtomicLong(NOW);

  /** A 1000-byte cap: a trim over it stops at 900. */
  ArtifactStore store;

  @BeforeEach
  void open() throws IOException {
    store = new ArtifactStore(temp.resolve("artifacts"), 1000, clock::get);
    store.prepare();
    assertFalse(store.mirrorOverCap(), "never walked: nothing to go by");
    store.trimMirror(); // as the proxy's start does: the estimate begins at the walked 0
  }

  /** {@code path} of the mirror part, {@code size} bytes, last read {@code hoursAgo} hours ago. */
  Path put(String path, int size, long hoursAgo) throws IOException {
    Path tmp = store.temporary("mirror", path);
    Files.write(tmp, new byte[size]);
    store.commit("mirror", path, tmp, "application/java-archive");
    Path file = store.file("mirror", path);
    Files.setLastModifiedTime(file, FileTime.fromMillis(NOW - hoursAgo * HOUR));
    return file;
  }

  @Test
  void underTheCapNothingIsEvicted() throws IOException {
    Path a = put("/maven/central/a.jar", 400, 5);
    Path b = put("/maven/central/b.jar", 500, 1);
    ArtifactStore.Trim trim = store.trimMirror();
    assertEquals(new ArtifactStore.Trim(900, 900, 0, 0, 0), trim);
    assertTrue(Files.exists(a));
    assertTrue(Files.exists(b));
    assertFalse(store.mirrorOverCap());
  }

  @Test
  void pastTheCapTheLeastRecentlyReadGoFirstDownToTheLowWaterMark() throws IOException {
    Path newest = put("/maven/central/newest.jar", 450, 1);
    Path oldest = put("/maven/central/oldest.jar", 100, 30);
    Path recent = put("/go/proxy/m/@v/v1.zip", 400, 2);
    Path older = put("/npm/npmjs/x/-/x-1.0.0.tgz", 100, 20);
    assertTrue(store.mirrorOverCap(), "1050 bytes committed over a 1000 cap");

    ArtifactStore.Trim trim = store.trimMirror();

    // 1050 → 950 is under the cap, the low-water mark (900) takes a second: 850.
    assertEquals(new ArtifactStore.Trim(1050, 850, 2, 200, 0), trim);
    assertFalse(Files.exists(oldest));
    assertFalse(Files.exists(older));
    assertFalse(
        Files.exists(temp.resolve("artifacts/.content-types/mirror/maven/central/oldest.jar")),
        "its content type goes with it");
    assertTrue(Files.exists(recent));
    assertTrue(Files.exists(newest));
    assertFalse(store.mirrorOverCap());
  }

  @Test
  void aFileBeingServedOrFilledIsNeverEvicted() throws IOException {
    Path served = put("/maven/central/served.jar", 400, 40);
    Path filled = put("/maven/central/filled.jar", 400, 30);
    Path idle = put("/maven/central/idle.jar", 400, 20);
    store.pin("mirror", "/maven/central/served.jar");
    store.pin("mirror", "/maven/central/filled.jar");
    // A fill in progress: its hidden temporary file is neither counted nor deleted.
    Path filling = store.temporary("mirror", "/maven/central/filling.jar");
    Files.write(filling, new byte[5000]);
    Files.setLastModifiedTime(filling, FileTime.fromMillis(NOW - 100 * HOUR));

    ArtifactStore.Trim trim = store.trimMirror();

    assertEquals(new ArtifactStore.Trim(1200, 800, 1, 400, 2), trim);
    assertTrue(Files.exists(served));
    assertTrue(Files.exists(filled));
    assertTrue(Files.exists(filling));
    assertFalse(Files.exists(idle));

    store.unpin("mirror", "/maven/central/served.jar");
    store.unpin("mirror", "/maven/central/filled.jar");
    put("/maven/central/more.jar", 400, 0);
    assertEquals(new ArtifactStore.Trim(1200, 800, 1, 400, 0), store.trimMirror());
    assertFalse(Files.exists(served), "unpinned, it is the oldest again");
    assertTrue(Files.exists(filled));
  }

  @Test
  void aHitMovesAMirrorFilesLastReadAndSoItsPlaceInTheOrder() throws IOException {
    Path read = put("/maven/central/read.jar", 400, 30);
    Path unread = put("/maven/central/unread.jar", 400, 20);
    Path third = put("/maven/central/third.jar", 400, 10);

    ArtifactStore.Hit hit = store.hit("mirror", "/maven/central/read.jar").orElseThrow();
    store.read("mirror", hit);
    assertEquals(NOW, Files.getLastModifiedTime(read).toMillis());

    store.trimMirror();
    assertTrue(Files.exists(read), "read now, it is the most recent");
    assertFalse(Files.exists(unread));
    assertTrue(Files.exists(third));
  }

  @Test
  void aHitTouchesAtMostOncePerIntervalAndNeverARegistryFile() throws IOException {
    Path file = put("/maven/central/a.jar", 10, 0);
    long recent = NOW - ArtifactStore.TOUCH_EVERY / 2;
    Files.setLastModifiedTime(file, FileTime.fromMillis(recent));
    store.read("mirror", store.hit("mirror", "/maven/central/a.jar").orElseThrow());
    assertEquals(recent, Files.getLastModifiedTime(file).toMillis(), "read recently enough");

    clock.set(NOW + ArtifactStore.TOUCH_EVERY);
    store.read("mirror", store.hit("mirror", "/maven/central/a.jar").orElseThrow());
    assertEquals(NOW + ArtifactStore.TOUCH_EVERY, Files.getLastModifiedTime(file).toMillis());

    Path tmp = store.temporary("registry", "/artifacts/maven/maven/x.jar");
    Files.write(tmp, new byte[10]);
    store.commit("registry", "/artifacts/maven/maven/x.jar", tmp, null);
    Path registry = store.file("registry", "/artifacts/maven/maven/x.jar");
    Files.setLastModifiedTime(registry, FileTime.fromMillis(NOW - 30 * HOUR));
    store.read("registry", store.hit("registry", "/artifacts/maven/maven/x.jar").orElseThrow());
    assertEquals(
        NOW - 30 * HOUR,
        Files.getLastModifiedTime(registry).toMillis(),
        "a registry file's mtime is the inventory sync's cut-off");
  }

  @Test
  void theRegistryPartIsNeverTrimmedBySize() throws IOException {
    Path tmp = store.temporary("registry", "/artifacts/maven/maven/big.jar");
    Files.write(tmp, new byte[5000]);
    store.commit("registry", "/artifacts/maven/maven/big.jar", tmp, null);
    Path mirror = put("/maven/central/a.jar", 100, 50);
    assertEquals(new ArtifactStore.Trim(100, 100, 0, 0, 0), store.trimMirror());
    assertTrue(Files.exists(store.file("registry", "/artifacts/maven/maven/big.jar")));
    assertTrue(Files.exists(mirror));
  }

  @Test
  void eachCommitCountsTowardsTheEstimateThatStartsAWalk() throws IOException {
    put("/maven/central/a.jar", 600, 3);
    assertFalse(store.mirrorOverCap());
    put("/maven/central/b.jar", 600, 2);
    assertTrue(store.mirrorOverCap());
    ArtifactStore.Trim trim = store.trimMirror();
    assertEquals(1, trim.evicted());
    assertEquals(600, trim.heldAfter());
    assertFalse(store.mirrorOverCap(), "set exactly by the walk");
  }
}
