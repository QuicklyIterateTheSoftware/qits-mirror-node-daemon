package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The image cache against a stand-in platform registry ({@link StandInRegistry}) that challenges
 * every request with a {@code Bearer} realm, wired as {@link Main#run} wires an images-only mirror:
 * {@link ImageStore} on a temp directory, {@link RegistryUpstream} and {@link ImageHttpServer}
 * serving the readiness doors. The registry and the image mirror are the one stand-in, the mirror's
 * names beginning with their slug.
 */
class ImageCacheEndToEndTest {

  static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
  static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";

  @TempDir Path temp;

  private Vertx vertx;
  private StandInRegistry registry;
  private ImageStore store;
  private ImageHttpServer server;
  private int port;

  /** {@link RegistryUpstream#RETRY_BUDGET} in production; short, so the suite stays quick. */
  private static final Duration BUDGET = Duration.ofSeconds(2);

  private final Random random = new Random(3005);
  private final HttpClient http =
      HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

  @BeforeEach
  void setUp() throws Exception {
    vertx = Vertx.vertx();
    registry = new StandInRegistry(vertx);
    start(MirrorNodeSettings.DEFAULT_IMAGES_MAX_BYTES, registry.origin());
  }

  /** (Re)starts the cache over {@code temp/images} with {@code maxBytes}, against {@code upstream}. */
  private void start(long maxBytes, String upstream) throws Exception {
    if (server != null) {
      server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
    store = ImageStore.open(temp.resolve("images"), maxBytes);
    HttpClient upstreamHttp =
        HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    ImageHttpServer[] self = new ImageHttpServer[1];
    GitHttpServer.Readiness readiness =
        new GitHttpServer.Readiness(
            () -> self[0].notReadyBecause() == null, () -> self[0].notReadyBecause());
    server =
        new ImageHttpServer(
            vertx,
            store,
            new RegistryUpstream(
                upstreamHttp,
                StandInRegistry.CLIENT_ID,
                StandInRegistry.CLIENT_SECRET,
                System::currentTimeMillis,
                Thread::sleep,
                BUDGET),
            upstream,
            readiness);
    self[0] = server;
    port =
        server
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS)
            .actualPort();
  }

  @AfterEach
  void tearDown() throws Exception {
    server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    registry.close();
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  @Test
  void aHeldBlobIsServedFromDiskAndTheSecondGetAsksNothingUpstream() throws Exception {
    // A large blob (teed to its first client) and a small one (filled, then sent).
    for (int size : new int[] {3 * 1024 * 1024 + 17, 2048}) {
      byte[] bytes = bytes(size);
      String digest = registry.blob("qits/app", bytes);
      String path = "/v2/r/qits/app/blobs/" + digest;

      HttpResponse<byte[]> first = send("GET", path, Map.of());
      assertEquals(200, first.statusCode());
      assertArrayEquals(bytes, first.body());
      assertEquals(digest, first.headers().firstValue("Docker-Content-Digest").orElseThrow());
      assertEquals(1, registry.count("GET", "/v2/qits/app/blobs/" + digest));
      assertTrue(Files.exists(blobFile(digest)), "held under its digest");

      HttpResponse<byte[]> second = send("GET", path, Map.of());
      assertEquals(200, second.statusCode());
      assertArrayEquals(bytes, second.body());
      assertEquals(String.valueOf(size), second.headers().firstValue("Content-Length").orElseThrow());
      assertEquals("application/octet-stream", second.headers().firstValue("Content-Type").orElseThrow());
      assertEquals(digest, second.headers().firstValue("Docker-Content-Digest").orElseThrow());

      HttpResponse<byte[]> head = send("HEAD", path, Map.of());
      assertEquals(200, head.statusCode());
      assertEquals(String.valueOf(size), head.headers().firstValue("Content-Length").orElseThrow());
      assertEquals(digest, head.headers().firstValue("Docker-Content-Digest").orElseThrow());
      assertEquals(1, registry.count("GET", "/v2/qits/app/blobs/" + digest), "no second fill");
      assertEquals(0, registry.count("HEAD", "/v2/qits/app/blobs/" + digest), "HEAD from disk");
    }
    // The challenge was answered once: Basic of the client at the realm, with service and scope.
    assertEquals(1, registry.tokenRequests.size(), registry.tokenRequests.toString());
    assertTrue(registry.tokenRequests.getFirst().contains("service=registry.test"));
    assertTrue(registry.tokenRequests.getFirst().contains("scope=repository%3Aqits%2Fapp%3Apull"));
  }

  @Test
  void concurrentRequestsForOneDigestFillItOnce() throws Exception {
    byte[] bytes = bytes(2 * 1024 * 1024);
    String digest = StandInRegistry.digest(bytes);
    registry.objects.put(
        "qits/app/blobs/" + digest,
        new StandInRegistry.Item("application/octet-stream", bytes, 500, false));
    List<CompletableFuture<HttpResponse<byte[]>>> pulls = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      pulls.add(
          http.sendAsync(
              request("GET", "/v2/r/qits/app/blobs/" + digest, Map.of()),
              HttpResponse.BodyHandlers.ofByteArray()));
    }
    for (var pull : pulls) {
      HttpResponse<byte[]> response = pull.get(30, TimeUnit.SECONDS);
      assertEquals(200, response.statusCode());
      assertArrayEquals(bytes, response.body());
    }
    assertEquals(1, registry.count("GET", "/v2/qits/app/blobs/" + digest));
  }

  @Test
  void aTagIsRevalidatedUpstreamEveryTimeAndNeverAnsweredStale() throws Exception {
    String v1 = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\",\"layers\":[]}";
    String d1 = registry.manifest("qits/app", "1.0", OCI_MANIFEST, v1);
    String path = "/v2/r/qits/app/manifests/1.0";
    Map<String, String> accept = Map.of("Accept", OCI_MANIFEST + ", " + OCI_INDEX);

    for (int i = 1; i <= 2; i++) {
      HttpResponse<byte[]> got = send("GET", path, accept);
      assertEquals(200, got.statusCode());
      assertEquals(v1, new String(got.body()));
      assertEquals(d1, got.headers().firstValue("Docker-Content-Digest").orElseThrow());
      assertEquals(OCI_MANIFEST, got.headers().firstValue("Content-Type").orElseThrow());
      assertEquals(i, registry.count("GET", "/v2/qits/app/manifests/1.0"), "asked upstream each time");
    }
    assertTrue(registry.accepts.getLast().contains(OCI_INDEX), "the client's Accept is forwarded");
    // Stored under the digest the tag answered: a pull by that digest asks nothing upstream.
    HttpResponse<byte[]> byDigest = send("GET", "/v2/r/qits/app/manifests/" + d1, Map.of());
    assertEquals(200, byDigest.statusCode());
    assertEquals(v1, new String(byDigest.body()));
    assertEquals(OCI_MANIFEST, byDigest.headers().firstValue("Content-Type").orElseThrow());
    assertEquals(0, registry.count("GET", "/v2/qits/app/manifests/" + d1));
    // HEAD by tag asks upstream too, and names the digest.
    HttpResponse<byte[]> head = send("HEAD", path, accept);
    assertEquals(200, head.statusCode());
    assertEquals(d1, head.headers().firstValue("Docker-Content-Digest").orElseThrow());
    assertEquals(1, registry.count("HEAD", "/v2/qits/app/manifests/1.0"));

    // The tag moves upstream: the next pull sees the new manifest at once.
    String v2 = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_INDEX + "\",\"manifests\":[]}";
    String d2 = registry.manifest("qits/app", "1.0", OCI_INDEX, v2);
    HttpResponse<byte[]> moved = send("GET", path, accept);
    assertEquals(v2, new String(moved.body()));
    assertEquals(d2, moved.headers().firstValue("Docker-Content-Digest").orElseThrow());
    assertEquals(OCI_INDEX, moved.headers().firstValue("Content-Type").orElseThrow());

    // Upstream fails for longer than the budget: the tag fails too, never the digest held for it.
    long asked = registry.count("GET", "/v2/qits/app/manifests/1.0");
    registry.failWith = 503;
    assertEquals(503, send("GET", path, accept).statusCode());
    assertTrue(
        registry.count("GET", "/v2/qits/app/manifests/1.0") > asked + 1, "asked again meanwhile");
    registry.failWith = 0;
    registry.objects.remove("qits/app/manifests/1.0");
    HttpResponse<byte[]> gone = send("GET", path, accept);
    assertEquals(404, gone.statusCode());
    assertEquals("MANIFEST_UNKNOWN", errorCode(gone));
  }

  @Test
  void bytesThatAreNotTheirDigestAreNeverStored() throws Exception {
    // A small blob is filled before it is sent: the lie is a 502.
    byte[] truth = bytes(4096);
    String digest = StandInRegistry.digest(truth);
    registry.objects.put(
        "qits/app/blobs/" + digest,
        new StandInRegistry.Item("application/octet-stream", bytes(4096), 0, false));
    assertEquals(502, send("GET", "/v2/r/qits/app/blobs/" + digest, Map.of()).statusCode());
    assertFalse(Files.exists(blobFile(digest)));
    assertEquals(502, send("GET", "/v2/r/qits/app/blobs/" + digest, Map.of()).statusCode());
    assertEquals(2, registry.count("GET", "/v2/qits/app/blobs/" + digest), "asked again, not held");

    // A large one is teed: the lie is found at its end, and the connection cut.
    byte[] large = bytes(2 * 1024 * 1024);
    String largeDigest = StandInRegistry.digest(large);
    registry.objects.put(
        "qits/app/blobs/" + largeDigest,
        new StandInRegistry.Item("application/octet-stream", bytes(2 * 1024 * 1024), 0, false));
    boolean delivered;
    try {
      HttpResponse<byte[]> cut = send("GET", "/v2/r/qits/app/blobs/" + largeDigest, Map.of());
      delivered = cut.statusCode() == 200 && java.util.Arrays.equals(large, cut.body());
    } catch (IOException reset) {
      delivered = false;
    }
    assertFalse(delivered, "a client never receives the wrong bytes as a whole answer");
    assertFalse(Files.exists(blobFile(largeDigest)));

    // A manifest by digest the same way.
    String json = "{\"schemaVersion\":2}";
    String manifestDigest = StandInRegistry.digest(json.getBytes());
    registry.objects.put(
        "qits/app/manifests/" + manifestDigest,
        new StandInRegistry.Item(OCI_MANIFEST, "{\"schemaVersion\":3}".getBytes(), 0, false));
    assertEquals(502, send("GET", "/v2/r/qits/app/manifests/" + manifestDigest, Map.of()).statusCode());
    assertFalse(Files.exists(blobFile(manifestDigest)));
  }

  @Test
  void everyWriteIsRefusedWith405AndNothingReachesUpstream() throws Exception {
    String digest = registry.blob("qits/app", bytes(64));
    for (String method : List.of("PUT", "POST", "PATCH", "DELETE")) {
      for (String path :
          List.of(
              "/v2/r/qits/app/blobs/" + digest,
              "/v2/r/qits/app/manifests/latest",
              "/v2/r/qits/app/blobs/uploads/")) {
        HttpResponse<byte[]> refused = send(method, path, Map.of());
        assertEquals(405, refused.statusCode(), method + " " + path);
        assertEquals("UNSUPPORTED", errorCode(refused), method + " " + path);
      }
    }
    for (String path :
        List.of(
            "/v2/r/qits/app/blobs/uploads/",
            "/v2/r/qits/app/blobs/uploads/0b6c",
            "/v2/r/qits/app/tags/list",
            "/v2/_catalog")) {
      assertEquals(405, send("GET", path, Map.of()).statusCode(), path);
    }
    assertEquals(404, send("GET", "/v2/x/qits/app/manifests/latest", Map.of()).statusCode());
    assertEquals(404, send("GET", "/v2/m/hub/library/alpine/manifests/3", Map.of()).statusCode());
    assertEquals(404, send("GET", "/elsewhere", Map.of()).statusCode());
    assertEquals(400, send("GET", "/v2/r/Qits/App/manifests/latest", Map.of()).statusCode());
    assertEquals(400, send("GET", "/v2/r/qits/app/blobs/latest", Map.of()).statusCode());
    assertTrue(registry.requests.isEmpty(), registry.requests.toString());

    // The base answers as a registry does, without a challenge.
    for (String base : List.of("/v2/", "/v2")) {
      HttpResponse<byte[]> v2 = send("GET", base, Map.of());
      assertEquals(200, v2.statusCode());
      assertEquals("{}", new String(v2.body()));
      assertEquals("registry/2.0", v2.headers().firstValue("Docker-Distribution-API-Version").orElseThrow());
    }
  }

  @Test
  void upstreamRefusalsPassThroughAndAConnectionFailureIs502() throws Exception {
    HttpResponse<byte[]> blob = send("GET", "/v2/r/qits/app/blobs/sha256:" + "a".repeat(64), Map.of());
    assertEquals(404, blob.statusCode());
    assertEquals("BLOB_UNKNOWN", errorCode(blob));
    assertTrue(blob.headers().firstValue("WWW-Authenticate").isEmpty(), "no challenge passed on");
    assertEquals(404, send("HEAD", "/v2/r/qits/app/blobs/sha256:" + "b".repeat(64), Map.of()).statusCode());
    assertEquals(404, send("GET", "/v2/r/hub/library/nothing/manifests/1", Map.of()).statusCode());
    registry.failWith = 500;
    assertEquals(500, send("GET", "/v2/r/qits/app/manifests/latest", Map.of()).statusCode());
    registry.failWith = 0;

    // A port nobody listens on is retried for the budget, and only then answered 502.
    start(MirrorNodeSettings.DEFAULT_IMAGES_MAX_BYTES, "http://127.0.0.1:" + closedPort());
    for (String path :
        List.of(
            "/v2/r/qits/app/manifests/latest", "/v2/r/qits/app/blobs/sha256:" + "c".repeat(64))) {
      long started = System.nanoTime();
      assertEquals(502, send("GET", path, Map.of()).statusCode(), path);
      long elapsed = (System.nanoTime() - started) / 1_000_000;
      assertTrue(elapsed >= BUDGET.toMillis(), "waited out the budget: " + elapsed + " ms");
    }
  }

  @Test
  void anUpstreamThatRefusesConnectionsAtFirstIsWaitedForAndAnswers() throws Exception {
    String manifest = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\",\"layers\":[]}";
    byte[] layer = bytes(2048);
    String layerDigest = StandInRegistry.digest(layer);
    StandInRegistry.Item manifestItem =
        new StandInRegistry.Item(OCI_MANIFEST, manifest.getBytes(), 0, false);
    Map<String, StandInRegistry.Item> objects =
        Map.of(
            "qits/app/manifests/1.0", manifestItem,
            "qits/app/blobs/" + layerDigest,
                new StandInRegistry.Item("application/octet-stream", layer, 0, false));
    int late = closedPort();
    start(MirrorNodeSettings.DEFAULT_IMAGES_MAX_BYTES, "http://127.0.0.1:" + late);
    // The tunnel comes back a second after the first request: the gateway's rollout is over.
    CompletableFuture<StandInRegistry> back =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                Thread.sleep(1000);
                return new StandInRegistry(vertx, late, objects);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    try {
      Map<String, String> accept = Map.of("Accept", OCI_MANIFEST);
      long started = System.nanoTime();
      HttpResponse<byte[]> head = send("HEAD", "/v2/r/qits/app/manifests/1.0", accept);
      assertEquals(200, head.statusCode());
      long waited = (System.nanoTime() - started) / 1_000_000;
      assertTrue(waited >= 900, "answered once the registry listened: " + waited + " ms");
      assertEquals(200, send("GET", "/v2/r/qits/app/manifests/1.0", accept).statusCode());
      HttpResponse<byte[]> blob = send("GET", "/v2/r/qits/app/blobs/" + layerDigest, Map.of());
      assertEquals(200, blob.statusCode());
      assertArrayEquals(layer, blob.body());
    } finally {
      back.get(10, TimeUnit.SECONDS).close();
    }
  }

  @Test
  void aGatewayErrorUpstreamIsRetriedUntilTheRegistryAnswers() throws Exception {
    String manifest = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\",\"layers\":[]}";
    registry.manifest("qits/app", "1.0", OCI_MANIFEST, manifest);
    String upstreamPath = "/v2/qits/app/manifests/1.0";
    for (int status : new int[] {502, 503, 504}) {
      long asked = registry.count("GET", upstreamPath);
      registry.failNext(2, status);
      HttpResponse<byte[]> got = send("GET", "/v2/r/qits/app/manifests/1.0", Map.of());
      assertEquals(200, got.statusCode(), "after " + status);
      assertEquals(manifest, new String(got.body()));
      assertEquals(asked + 3, registry.count("GET", upstreamPath), "two refused, one answered");
    }
  }

  @Test
  void anUpstreamThatDropsEveryConnectionIsAskedAgainAndThen502() throws Exception {
    AtomicInteger accepted = new AtomicInteger();
    try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Thread dropper =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (!socket.isClosed()) {
                      try (Socket connection = socket.accept()) {
                        accepted.incrementAndGet();
                      } catch (IOException closed) {
                        return;
                      }
                    }
                  });
      String upstream = "http://127.0.0.1:" + socket.getLocalPort();
      start(MirrorNodeSettings.DEFAULT_IMAGES_MAX_BYTES, upstream);
      assertEquals(502, send("GET", "/v2/r/qits/app/manifests/1.0", Map.of()).statusCode());
      // 0, 0.5, 1.5 and 2 s into a 2 s budget: four attempts, however the client counts its own.
      assertTrue(accepted.get() >= 4, "connections: " + accepted.get());
      socket.close();
      dropper.join(5000);
    }
  }

  @Test
  void refusalsOtherThanAGatewayErrorPassThroughAfterOneRequest() throws Exception {
    String path = "/v2/r/qits/app/manifests/latest";
    String upstreamPath = "/v2/qits/app/manifests/latest";

    // A 401 to the minted token: the one mint, the one request with it, and no retry.
    registry.failWith = 401;
    HttpResponse<byte[]> unauthorized = send("GET", path, Map.of());
    assertEquals(401, unauthorized.statusCode());
    assertTrue(unauthorized.headers().firstValue("WWW-Authenticate").isEmpty());
    assertEquals(1, registry.count("GET", upstreamPath));
    assertEquals(1, registry.tokenRequests.size());
    // With a token held: the request, the one re-mint, the request again — and that answer.
    assertEquals(401, send("GET", path, Map.of()).statusCode());
    assertEquals(3, registry.count("GET", upstreamPath));
    assertEquals(2, registry.tokenRequests.size());

    for (int status : new int[] {403, 404, 429, 500}) {
      registry.failWith = status;
      long asked = registry.count("GET", upstreamPath);
      assertEquals(status, send("GET", path, Map.of()).statusCode());
      assertEquals(asked + 1, registry.count("GET", upstreamPath), "asked once for " + status);
    }
    registry.failWith = 0;
  }

  @Test
  void aTokenRealmWithoutItsBackendIsAskedAgainAndARefusingOneIsNot() throws Exception {
    String manifest = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\",\"layers\":[]}";
    registry.manifest("qits/app", "1.0", OCI_MANIFEST, manifest);
    String path = "/v2/r/qits/app/manifests/1.0";

    registry.failTokenNext(1, 500);
    assertEquals(502, send("GET", path, Map.of()).statusCode());
    assertEquals(1, registry.tokenRequests.size(), "a realm's 500 is not asked again");

    registry.failTokenNext(1, 503);
    HttpResponse<byte[]> got = send("GET", path, Map.of());
    assertEquals(200, got.statusCode());
    assertEquals(manifest, new String(got.body()));
    assertEquals(3, registry.tokenRequests.size(), "a realm's 503 is asked again");
  }

  @Test
  void theImageMirrorIsReachedUnderItsSlugAndARedirectedBlobLosesTheBearer() throws Exception {
    String manifest = "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\"}";
    String digest = registry.manifest("hub/library/alpine", "3.22", OCI_MANIFEST, manifest);
    HttpResponse<byte[]> got = send("GET", "/v2/r/hub/library/alpine/manifests/3.22", Map.of());
    assertEquals(200, got.statusCode());
    assertEquals(digest, got.headers().firstValue("Docker-Content-Digest").orElseThrow());
    assertEquals(1, registry.count("GET", "/v2/hub/library/alpine/manifests/3.22"));

    byte[] layer = bytes(1500 * 1024);
    String layerDigest = StandInRegistry.digest(layer);
    registry.objects.put(
        "hub/library/alpine/blobs/" + layerDigest,
        new StandInRegistry.Item("application/octet-stream", layer, 0, true));
    HttpResponse<byte[]> redirected =
        send("GET", "/v2/r/hub/library/alpine/blobs/" + layerDigest, Map.of());
    assertEquals(200, redirected.statusCode());
    assertArrayEquals(layer, redirected.body());
    assertEquals(List.of("-"), registry.storageAuthorizations, "the bearer stays on its origin");
    assertTrue(Files.exists(blobFile(layerDigest)));
  }

  @Test
  void aboveItsCapTheCacheEvictsTheLeastRecentlyRead() throws Exception {
    int size = 100 * 1024;
    start(size * 5 / 2, registry.origin());
    String a = registry.blob("qits/app", bytes(size));
    String b = registry.blob("qits/app", bytes(size));
    String c = registry.blob("qits/app", bytes(size));
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + a, Map.of()).statusCode());
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + b, Map.of()).statusCode());
    // a is read again, so b is now the least recently read.
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + a, Map.of()).statusCode());
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + c, Map.of()).statusCode());

    assertTrue(Files.exists(blobFile(a)));
    assertFalse(Files.exists(blobFile(b)), "b was evicted");
    assertTrue(Files.exists(blobFile(c)));
    assertTrue(store.totalBytes() <= size * 5 / 2, "under the cap: " + store.totalBytes());
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + b, Map.of()).statusCode());
    assertEquals(2, registry.count("GET", "/v2/qits/app/blobs/" + b), "b is filled again");
    assertFalse(Files.exists(blobFile(a)), "and a, read least recently now, made room for it");

    // The index is rebuilt from disk at start: what is held stays held.
    start(size * 5 / 2, registry.origin());
    assertTrue(store.totalBytes() <= size * 5 / 2);
    assertEquals(200, send("GET", "/v2/r/qits/app/blobs/" + c, Map.of()).statusCode());
    assertEquals(1, registry.count("GET", "/v2/qits/app/blobs/" + c), "still held after a restart");
  }

  @Test
  void anImagesOnlyMirrorServesLiveAndItsReadinessAndTheProbeFindsIt() throws Exception {
    assertEquals(200, send("GET", "/ready", Map.of()).statusCode());
    assertEquals(200, send("GET", "/ready/images", Map.of()).statusCode());
    assertEquals(503, send("GET", "/ready/git", Map.of()).statusCode());
    assertEquals(503, send("GET", "/ready/artifacts", Map.of()).statusCode());
    assertEquals(200, send("GET", "/live", Map.of()).statusCode());
    Map<String, String> env =
        Map.of(
            MirrorNodeSettings.GIT, "false",
            MirrorNodeSettings.IMAGES, "true",
            MirrorNodeSettings.IMAGES_BIND_ADDRESS, "127.0.0.1",
            MirrorNodeSettings.IMAGES_PORT, String.valueOf(port));
    assertEquals(
        Probe.LIVE,
        Probe.run(env::get, new java.io.PrintStream(java.io.OutputStream.nullOutputStream())));
  }

  // --- helpers ------------------------------------------------------------------------------------

  /** A loopback port nobody listens on, as long as nobody else takes it meanwhile. */
  private static int closedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private Path blobFile(String digest) {
    return temp.resolve("images")
        .resolve("blobs")
        .resolve("sha256")
        .resolve(digest.substring("sha256:".length()));
  }

  private byte[] bytes(int size) {
    byte[] bytes = new byte[size];
    random.nextBytes(bytes);
    return bytes;
  }

  private HttpRequest request(String method, String path, Map<String, String> headers) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .method(
                method,
                "GET".equals(method) || "HEAD".equals(method) || "DELETE".equals(method)
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString("{}"));
    headers.forEach(request::header);
    return request.build();
  }

  private HttpResponse<byte[]> send(String method, String path, Map<String, String> headers)
      throws Exception {
    return http.send(request(method, path, headers), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static String errorCode(HttpResponse<byte[]> response) {
    return new JsonObject(new String(response.body()))
        .getJsonArray("errors")
        .getJsonObject(0)
        .getString("code");
  }
}
