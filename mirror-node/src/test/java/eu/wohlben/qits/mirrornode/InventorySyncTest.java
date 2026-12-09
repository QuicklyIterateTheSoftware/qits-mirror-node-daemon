package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The inventory sync (qits-3020) against a stand-in qits-artifacts and qits-mirror that answer the
 * inventories page by page: what a complete read deletes, and every way it deletes nothing.
 */
class InventorySyncTest {

  static final String JAR = "/artifacts/maven/maven/eu/x/lib/1.0/lib-1.0.jar";
  static final String GONE_JAR = "/artifacts/maven/maven/eu/x/lib/0.9/lib-0.9.jar";
  static final String TGZ = "/artifacts/npm/npm/@qits/x/-/x-1.0.0.tgz";
  static final String GONE_TGZ = "/artifacts/npm/npm/@qits/x/-/x-0.9.0.tgz";

  /** Well before any run: an entry put in place before the read began. */
  static final long OLD = 1_000_000L;

  @TempDir Path temp;

  private HttpServer server;
  private String origin;

  /** Each inventory path's answer to a page: the {@code after} cursor (null first) to a response. */
  private final Map<String, Function<String, Answer>> pages = new ConcurrentHashMap<>();

  /** Every request the stand-in was asked, as path and query. */
  private final List<String> asked = new ArrayList<>();

  record Answer(int status, String body) {}

  private ArtifactStore artifacts;
  private Path imagesDir;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          String query = exchange.getRequestURI().getRawQuery();
          synchronized (asked) {
            asked.add(path + (query == null ? "" : "?" + query));
          }
          String after = null;
          if (query != null && query.startsWith("after=")) {
            after = java.net.URLDecoder.decode(query.substring(6), StandardCharsets.UTF_8);
          }
          Function<String, Answer> page = pages.get(path);
          Answer answer = page == null ? new Answer(404, "{}") : page.apply(after);
          byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
    origin = "http://127.0.0.1:" + server.getAddress().getPort();
    artifacts = new ArtifactStore(temp.resolve("artifacts"));
    artifacts.prepare();
    imagesDir = temp.resolve("images");
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  // --- the stand-in ------------------------------------------------------------------------------

  /** {@code path} answers {@code entries} under {@code field} in pages of {@code size}. */
  private void serve(String path, String field, List<String> entries, int size) {
    List<String> sorted = entries.stream().sorted().toList();
    pages.put(
        path,
        after -> {
          int from = after == null ? 0 : sorted.indexOf(after) + 1;
          int to = Math.min(from + size, sorted.size());
          List<String> page = sorted.subList(from, to);
          Object next = to < sorted.size() ? page.getLast() : null;
          return new Answer(
              200, new JsonObject().put(field, new JsonArray(page)).put("next", next).encode());
        });
  }

  private void files(String... paths) {
    serve(InventorySync.FILES, "paths", List.of(paths), 2);
  }

  private void registryDigests(String... digests) {
    serve(InventorySync.ARTIFACTS_DIGESTS, "digests", List.of(digests), 2);
  }

  private void mirrorDigests(String... digests) {
    serve(InventorySync.MIRROR_DIGESTS, "digests", List.of(digests), 2);
  }

  private InventorySync sync(boolean withArtifacts, ImageStore images) {
    HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    return new InventorySync(
        new Inventory(http, () -> "a-token", Duration.ofSeconds(5)),
        withArtifacts ? artifacts : null,
        origin,
        images,
        origin,
        System::currentTimeMillis);
  }

  // --- the caches --------------------------------------------------------------------------------

  /** A registry-part file put in place at {@code mtime}, with its content type. */
  private Path cached(String path, long mtime) throws IOException {
    Path temporary = artifacts.temporary("registry", path);
    Files.writeString(temporary, "bytes of " + path);
    artifacts.commit("registry", path, temporary, "application/octet-stream");
    Path file = artifacts.file("registry", path);
    Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
    return file;
  }

  private Path typeOf(String path) {
    return artifacts.root().resolve(ArtifactStore.TYPES).resolve("registry").resolve(path.substring(1));
  }

  static String hex(char c) {
    return String.valueOf(c).repeat(64);
  }

  /** Writes a held digest at {@code mtime} before the store is opened. */
  private void held(String hex, long mtime, boolean manifest) throws IOException {
    Path blobs = imagesDir.resolve("blobs").resolve("sha256");
    Files.createDirectories(blobs);
    Files.writeString(blobs.resolve(hex), "bytes of " + hex);
    if (manifest) {
      Files.writeString(blobs.resolve(hex + ".type"), "application/vnd.oci.image.manifest.v1+json");
    }
    Files.setLastModifiedTime(blobs.resolve(hex), FileTime.fromMillis(mtime));
  }

  private boolean holds(String hex) {
    return Files.exists(imagesDir.resolve("blobs").resolve("sha256").resolve(hex));
  }

  private ImageStore openImages() throws IOException {
    return ImageStore.open(imagesDir, MirrorNodeSettings.DEFAULT_IMAGES_MAX_BYTES);
  }

  // --- the registry part -------------------------------------------------------------------------

  @Test
  void aCompleteInventoryDeletesWhatItNoLongerNamesAndKeepsTheRest() throws Exception {
    Path jar = cached(JAR, OLD);
    Path goneJar = cached(GONE_JAR, OLD);
    Path tgz = cached(TGZ, OLD);
    Path goneTgz = cached(GONE_TGZ, OLD);
    Path pom = cached("/artifacts/maven/maven/eu/x/lib/1.0/lib-1.0.pom", OLD);
    // Five entries in pages of two: three pages, each asked after the last.
    files(JAR, TGZ, "/artifacts/maven/maven/eu/x/lib/1.0/lib-1.0.pom", "/a", "/b");

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertNull(outcome.reason(), outcome.summary());
    assertEquals(3, outcome.kept());
    assertEquals(2, outcome.deleted());
    assertTrue(Files.exists(jar) && Files.exists(tgz) && Files.exists(pom));
    assertFalse(Files.exists(goneJar), "the GC removed it, so the node drops it");
    assertFalse(Files.exists(goneTgz));
    assertFalse(Files.exists(typeOf(GONE_JAR)), "its content type goes with it");
    assertTrue(Files.exists(typeOf(JAR)));
    assertEquals(3, asked.size(), "every page is read: " + asked);
    assertTrue(asked.get(1).startsWith(InventorySync.FILES + "?after="), asked.toString());
  }

  @Test
  void aChecksumIsKeptWhileTheFileItBelongsToIsListed() throws Exception {
    List<Path> kept = new ArrayList<>();
    List<Path> gone = new ArrayList<>();
    for (String suffix : InventorySync.CHECKSUMS) {
      kept.add(cached(JAR + suffix, OLD));
      gone.add(cached(GONE_JAR + suffix, OLD));
    }
    files(JAR);

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertNull(outcome.reason(), outcome.summary());
    kept.forEach(file -> assertTrue(Files.exists(file), file + " checksums a listed file"));
    gone.forEach(file -> assertFalse(Files.exists(file), file + " checksums a file the GC removed"));
  }

  @Test
  void a503FromTheStoreBeingCopiedDeletesNothing() throws Exception {
    Path goneJar = cached(GONE_JAR, OLD);
    pages.put(
        InventorySync.FILES,
        after ->
            new Answer(
                503,
                "{\"message\":\"the inventory is not complete: this store is still being copied\"}"));

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertFalse(outcome.complete());
    assertTrue(outcome.summary().contains("nothing deleted because"), outcome.summary());
    assertTrue(outcome.reason().contains("503"), outcome.reason());
    assertTrue(outcome.reason().contains("still being copied"), outcome.reason());
    assertTrue(Files.exists(goneJar));
  }

  @Test
  void aPageFailingPartWayDeletesNothing() throws Exception {
    Path goneJar = cached(GONE_JAR, OLD);
    pages.put(
        InventorySync.FILES,
        after ->
            after == null
                ? new Answer(200, "{\"paths\":[\"" + JAR + "\"],\"next\":\"" + JAR + "\"}")
                : new Answer(500, ""));

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertTrue(outcome.reason().contains("500"), outcome.summary());
    assertTrue(Files.exists(goneJar), "the first page alone is not the inventory");
  }

  @Test
  void aMalformedOrStuckPageDeletesNothing() throws Exception {
    Path goneJar = cached(GONE_JAR, OLD);
    for (String body :
        List.of(
            "not json",
            "{\"next\":null}",
            "{\"paths\":[1],\"next\":null}",
            "{\"paths\":[]}",
            // A cursor that does not move would page for ever.
            "{\"paths\":[\"" + JAR + "\"],\"next\":\"" + JAR + "\"}")) {
      pages.put(InventorySync.FILES, after -> new Answer(200, body));
      InventorySync.Outcome outcome = sync(true, null).registry();
      assertFalse(outcome.complete(), body + ": " + outcome.summary());
      assertTrue(Files.exists(goneJar), body);
    }
  }

  @Test
  void anUnreachableUpstreamDeletesNothing() throws Exception {
    Path goneJar = cached(GONE_JAR, OLD);
    server.stop(0);

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertFalse(outcome.complete(), outcome.summary());
    assertTrue(Files.exists(goneJar));
  }

  @Test
  void aFileWrittenAfterTheReadBeganIsKept() throws Exception {
    files(JAR);
    // Put in place while the pages are read: its own page may already have gone by.
    long now = System.currentTimeMillis();
    Path young = cached(GONE_JAR, now + 60_000);

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertEquals(1, outcome.young(), outcome.summary());
    assertEquals(0, outcome.deleted());
    assertTrue(Files.exists(young));
  }

  @Test
  void aFileJustFilledCarriesTheMomentItWasPutInPlace() throws Exception {
    long before = System.currentTimeMillis();
    Path temporary = artifacts.temporary("registry", GONE_JAR);
    Files.writeString(temporary, "bytes");
    Files.setLastModifiedTime(temporary, FileTime.fromMillis(OLD));
    artifacts.commit("registry", GONE_JAR, temporary, null);
    assertTrue(
        Files.getLastModifiedTime(artifacts.file("registry", GONE_JAR)).toMillis() >= before - 1000,
        "a slow download's last write is not when it became servable");
  }

  @Test
  void aFileBeingServedOrFilledIsKept() throws Exception {
    Path goneJar = cached(GONE_JAR, OLD);
    files(JAR);
    artifacts.pin("registry", GONE_JAR);

    InventorySync.Outcome busy = sync(true, null).registry();

    assertEquals(1, busy.busy(), busy.summary());
    assertTrue(Files.exists(goneJar));

    artifacts.unpin("registry", GONE_JAR);
    InventorySync.Outcome after = sync(true, null).registry();
    assertEquals(1, after.deleted(), after.summary());
    assertFalse(Files.exists(goneJar));
  }

  @Test
  void theMirrorPartIsNeverTouched() throws Exception {
    Path temporary = artifacts.temporary("mirror", "/maven/central/org/x/1.0/x-1.0.jar");
    Files.writeString(temporary, "third-party bytes");
    artifacts.commit("mirror", "/maven/central/org/x/1.0/x-1.0.jar", temporary, null);
    Path central = artifacts.file("mirror", "/maven/central/org/x/1.0/x-1.0.jar");
    Files.setLastModifiedTime(central, FileTime.fromMillis(OLD));
    files();

    sync(true, null).run();

    assertTrue(Files.exists(central), "qits-mirror's eviction is not followed");
    assertTrue(asked.stream().noneMatch(a -> a.startsWith("/mirror/")), asked.toString());
  }

  @Test
  void aFillInProgressIsNotACachedFile() throws Exception {
    Path temporary = artifacts.temporary("registry", GONE_JAR);
    Files.writeString(temporary, "half a download");
    Files.setLastModifiedTime(temporary, FileTime.fromMillis(OLD));
    files();

    InventorySync.Outcome outcome = sync(true, null).registry();

    assertEquals(0, outcome.deleted() + outcome.kept(), outcome.summary());
    assertTrue(Files.exists(temporary));
  }

  // --- the images --------------------------------------------------------------------------------

  @Test
  void aDigestIsKeptWhileEitherInventoryNamesItAndDeletedWhenNeitherDoes() throws Exception {
    held(hex('a'), OLD, true);
    held(hex('b'), OLD, false);
    held(hex('c'), OLD, false);
    held(hex('d'), OLD, true);
    ImageStore images = openImages();
    registryDigests("sha256:" + hex('a'), "sha256:" + hex('e'));
    mirrorDigests("sha256:" + hex('b'), "sha256:" + hex('f'), "sha256:" + hex('0'));

    InventorySync.Outcome outcome = sync(false, images).images();

    assertNull(outcome.reason(), outcome.summary());
    assertEquals(2, outcome.kept());
    assertEquals(2, outcome.deleted());
    assertTrue(holds(hex('a')), "the registry still holds it");
    assertTrue(holds(hex('b')), "the image mirror still holds it");
    assertFalse(holds(hex('c')));
    assertFalse(holds(hex('d')));
    assertFalse(
        Files.exists(imagesDir.resolve("blobs/sha256/" + hex('d') + ".type")),
        "a manifest's media type goes with it");
    assertTrue(images.held(hex('c')).isEmpty(), "the index forgets it too");
    assertEquals(
        Files.size(imagesDir.resolve("blobs/sha256/" + hex('a')))
            + Files.size(imagesDir.resolve("blobs/sha256/" + hex('a') + ".type"))
            + Files.size(imagesDir.resolve("blobs/sha256/" + hex('b'))),
        images.totalBytes(),
        "the cache's size drops by what was deleted");
  }

  @Test
  void eitherDigestInventoryIncompleteDeletesNoImage() throws Exception {
    held(hex('c'), OLD, false);
    ImageStore images = openImages();

    registryDigests("sha256:" + hex('a'));
    pages.put(InventorySync.MIRROR_DIGESTS, after -> new Answer(502, ""));
    InventorySync.Outcome mirrorDown = sync(false, images).images();
    assertTrue(mirrorDown.reason().startsWith("qits-mirror's digests"), mirrorDown.summary());
    assertTrue(holds(hex('c')));

    mirrorDigests("sha256:" + hex('b'));
    pages.put(
        InventorySync.ARTIFACTS_DIGESTS,
        after -> new Answer(503, "{\"message\":\"the inventory is not complete\"}"));
    InventorySync.Outcome registryCopying = sync(false, images).images();
    assertTrue(registryCopying.reason().startsWith("qits-artifacts' digests"), registryCopying.summary());
    assertTrue(holds(hex('c')));
  }

  @Test
  void aDigestFilledOrReadAfterTheReadBeganIsKept() throws Exception {
    held(hex('c'), OLD, false);
    held(hex('d'), System.currentTimeMillis() + 60_000, false);
    ImageStore images = openImages();
    // Served since: a read moves its mtime to now, past the read's start.
    registryDigests();
    mirrorDigests();
    long start = System.currentTimeMillis() - 1;
    images.read(hex('c'));
    InventorySync sync =
        new InventorySync(
            new Inventory(
                HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(),
                () -> "a-token",
                Duration.ofSeconds(5)),
            null,
            origin,
            images,
            origin,
            () -> start);

    InventorySync.Outcome outcome = sync.images();

    assertEquals(2, outcome.young(), outcome.summary());
    assertTrue(holds(hex('c')) && holds(hex('d')));
  }

  @Test
  void aDigestBeingServedOrFilledIsKept() throws Exception {
    held(hex('c'), OLD, false);
    held(hex('d'), OLD, false);
    ImageStore images = openImages();
    registryDigests();
    mirrorDigests();
    images.pin(hex('c'));
    // A second fill of a held digest only happens after an operator removed its file; what matters
    // is that a digest with a fill running is not removed under it.
    ImageStore.Begun fill = images.begin(hex('d'));

    InventorySync.Outcome outcome = sync(false, images).images();

    assertEquals(2, outcome.busy(), outcome.summary());
    assertTrue(holds(hex('c')) && holds(hex('d')));
    images.unpin(hex('c'));
    fill.fill().abandon(502, "test");
    assertEquals(2, sync(false, images).images().deleted());
  }

  // --- the schedule ------------------------------------------------------------------------------

  @Test
  void aNodeThatWasOfflineCatchesUpOnItsFirstRunAtStart() throws Exception {
    // What the GC removed while the node was away is simply no longer listed when it comes back.
    Path goneJar = cached(GONE_JAR, OLD);
    held(hex('c'), OLD, false);
    ImageStore images = openImages();
    files(JAR);
    registryDigests();
    mirrorDigests();
    InventorySync sync = sync(true, images);
    try {
      // An interval far longer than the test: only the run at start can do it.
      sync.start(Duration.ofDays(1));
      long deadline = System.currentTimeMillis() + 10_000;
      while ((Files.exists(goneJar) || holds(hex('c'))) && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
    } finally {
      sync.stop();
    }
    assertFalse(Files.exists(goneJar), "the registry part caught up at start");
    assertFalse(holds(hex('c')), "the image cache caught up at start");
  }

  @Test
  void theScheduleRunsAgainOnItsInterval() throws Exception {
    files(JAR);
    InventorySync sync = sync(true, null);
    try {
      sync.start(Duration.ofMillis(50));
      long deadline = System.currentTimeMillis() + 10_000;
      while (count(InventorySync.FILES) < 3 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
    } finally {
      sync.stop();
    }
    assertTrue(count(InventorySync.FILES) >= 3, asked.toString());
  }

  @Test
  void eachRunSaysWhatItDeletedOrWhyNot() throws Exception {
    cached(GONE_JAR, OLD);
    files(JAR);
    pages.put(InventorySync.ARTIFACTS_DIGESTS, after -> new Answer(503, ""));
    InventorySync sync = sync(true, openImages());

    List<InventorySync.Outcome> outcomes = sync.run();

    assertEquals(2, outcomes.size());
    assertEquals(
        "inventory sync, registry files: 0 kept, 1 deleted, 0 skipped (0 written since the read began, 0 in use)",
        outcomes.get(0).summary());
    assertTrue(
        outcomes.get(1).summary().startsWith("inventory sync, images: nothing deleted because qits-artifacts' digests: "),
        outcomes.get(1).summary());
  }

  private long count(String path) {
    synchronized (asked) {
      return asked.stream().filter(a -> a.equals(path)).count();
    }
  }

  @Test
  void theIntervalIsSixHoursUnlessSet() throws Exception {
    Map<String, String> env = new java.util.HashMap<>();
    assertEquals(Duration.ofHours(6), MirrorNodeSettings.inventoryInterval(env::get));
    env.put(MirrorNodeSettings.INVENTORY_INTERVAL, "30m");
    assertEquals(Duration.ofMinutes(30), MirrorNodeSettings.inventoryInterval(env::get));
    env.put(MirrorNodeSettings.INVENTORY_INTERVAL, "PT2H");
    assertEquals(Duration.ofHours(2), MirrorNodeSettings.inventoryInterval(env::get));
    env.put(MirrorNodeSettings.INVENTORY_INTERVAL, "1d");
    assertEquals(Duration.ofDays(1), MirrorNodeSettings.inventoryInterval(env::get));
    for (String bad : List.of("soon", "0s", "-5m", "PT0.1S")) {
      env.put(MirrorNodeSettings.INVENTORY_INTERVAL, bad);
      assertThrows(
          MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.inventoryInterval(env::get), bad);
    }
  }
}
