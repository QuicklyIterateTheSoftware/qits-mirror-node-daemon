package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.core.Vertx;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The artifacts part against two stub upstreams (a qits-artifacts and a qits-mirror stand-in), wired
 * as {@link Main#run} wires it with the git part off.
 */
class ArtifactsProxyTest {

  static final String TOKEN = "node-mirror-token";
  static final String JAR = "/artifacts/maven/maven/eu/wohlben/qits/demo/1.2.3/demo-1.2.3.jar";
  static final String METADATA = "/artifacts/maven/maven/eu/wohlben/qits/demo/maven-metadata.xml";

  @TempDir Path temp;

  private Stub registry;
  private Stub mirror;
  private Vertx vertx;
  private ArtifactsProxy proxy;
  private GitHttpServer server;
  private int port;
  private final AtomicBoolean tokenAvailable = new AtomicBoolean(true);
  private final HttpClient http =
      HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

  @BeforeEach
  void setUp() throws Exception {
    registry = new Stub();
    mirror = new Stub();
    vertx = Vertx.vertx();
    TokenSource bearer =
        () -> {
          if (!tokenAvailable.get()) {
            throw new IOException("the token endpoint answered 503");
          }
          return TOKEN;
        };
    proxy =
        new ArtifactsProxy(
            vertx,
            new ArtifactStore(temp.resolve("artifacts")),
            registry.origin(),
            mirror.origin(),
            HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5))
                .build(),
            bearer,
            Duration.ofSeconds(5));
    server = new GitHttpServer(vertx, temp.resolve("data"), null, null, proxy, null);
    port = listen(server);
  }

  @AfterEach
  void tearDown() throws Exception {
    proxy.stop();
    server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    registry.close();
    mirror.close();
  }

  @Test
  void aJarIsFetchedOnceAndThenServedWithItsTypeWhileTheUpstreamIsDown() throws Exception {
    byte[] jar = new byte[300_000];
    new java.util.Random(7).nextBytes(jar);
    registry.answer(JAR, 200, "application/java-archive", jar);
    proxy.start();

    HttpResponse<byte[]> first = get("/artifacts/registry" + JAR, Map.of("Authorization", "Bearer lease-secret"));
    assertEquals(200, first.statusCode());
    assertArrayEquals(jar, first.body());
    assertEquals(1, registry.hits(JAR));
    // The node's own bearer went upstream; the lease's never did.
    assertEquals(List.of("Bearer " + TOKEN), registry.authorizations(JAR));

    registry.close();
    HttpResponse<byte[]> second = get("/artifacts/registry" + JAR, Map.of());
    assertEquals(200, second.statusCode());
    assertArrayEquals(jar, second.body());
    assertEquals("application/java-archive", second.headers().firstValue("Content-Type").orElseThrow());
    HttpResponse<byte[]> head = send("HEAD", "/artifacts/registry" + JAR);
    assertEquals(200, head.statusCode());
    assertEquals(String.valueOf(jar.length), head.headers().firstValue("Content-Length").orElseThrow());

    // A miss while the upstream is down is a 502 the client can retry.
    assertEquals(502, get("/artifacts/registry" + JAR.replace("1.2.3", "1.2.4"), Map.of()).statusCode());
    assertEquals(502, get("/artifacts/registry" + METADATA, Map.of()).statusCode());
  }

  @Test
  void concurrentMissesOfOnePathShareOneDownload() throws Exception {
    byte[] jar = "slow jar".getBytes(StandardCharsets.UTF_8);
    registry.answer(JAR, 200, "application/java-archive", jar);
    registry.delayMillis = 500;
    ExecutorService clients = Executors.newFixedThreadPool(5);
    try {
      List<Future<HttpResponse<byte[]>>> answers = new java.util.ArrayList<>();
      for (int i = 0; i < 5; i++) {
        answers.add(clients.submit(() -> get("/artifacts/registry" + JAR, Map.of())));
      }
      for (Future<HttpResponse<byte[]>> answer : answers) {
        assertArrayEquals(jar, answer.get(30, TimeUnit.SECONDS).body());
      }
    } finally {
      clients.shutdownNow();
    }
    assertEquals(1, registry.hits(JAR));
  }

  @Test
  void metadataAndPackumentsAreForwardedEveryTimeWithTheirTarballsPointedAtTheMirror()
      throws Exception {
    registry.answer(METADATA, 200, "application/xml", "<metadata/>".getBytes(StandardCharsets.UTF_8));
    String packument =
        "{\"name\":\"lodash\",\"versions\":{\"4.17.21\":{\"dist\":{\"tarball\":\""
            + mirror.origin()
            + "/npm/npmjs/lodash/-/lodash-4.17.21.tgz\",\"integrity\":\"sha512-ü\"}}}}";
    mirror.answer("/npm/npmjs/lodash", 200, "application/json", packument.getBytes(StandardCharsets.UTF_8));
    mirror.answer(
        "/npm/npmjs/lodash/-/lodash-4.17.21.tgz", 200, "application/octet-stream", new byte[] {1, 2, 3});
    String scoped =
        "{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\""
            + registry.origin()
            + "/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz\"}}}}";
    registry.answer(
        "/artifacts/npm/npm/@qits%2fangular",
        200,
        "application/vnd.npm.install-v1+json",
        scoped.getBytes(StandardCharsets.UTF_8));

    for (int i = 0; i < 2; i++) {
      HttpResponse<byte[]> metadata = get("/artifacts/registry" + METADATA, Map.of());
      assertEquals("<metadata/>", new String(metadata.body(), StandardCharsets.UTF_8));
      HttpResponse<byte[]> lodash = get("/artifacts/mirror/npm/npmjs/lodash", Map.of());
      assertEquals(200, lodash.statusCode());
      String body = new String(lodash.body(), StandardCharsets.UTF_8);
      String local = "http://127.0.0.1:" + port + "/artifacts/mirror/npm/npmjs/lodash/-/lodash-4.17.21.tgz";
      assertTrue(body.contains("\"tarball\":\"" + local + "\""), body);
      assertTrue(body.contains("sha512-ü"), "UTF-8 passes through untouched: " + body);
      assertEquals(
          String.valueOf(lodash.body().length),
          lodash.headers().firstValue("Content-Length").orElseThrow());
    }
    assertEquals(2, registry.hits(METADATA));
    assertEquals(2, mirror.hits("/npm/npmjs/lodash"));

    // A scoped packument, its slash encoded as npm sends it, is forwarded verbatim and rewritten.
    HttpResponse<byte[]> angular = get("/artifacts/registry/artifacts/npm/npm/@qits%2fangular", Map.of());
    assertEquals(200, angular.statusCode());
    assertTrue(
        new String(angular.body(), StandardCharsets.UTF_8)
            .contains("http://127.0.0.1:" + port + "/artifacts/registry/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz"));

    // The rewritten tarball url comes through the cache.
    String tarball = "/artifacts/mirror/npm/npmjs/lodash/-/lodash-4.17.21.tgz";
    assertArrayEquals(new byte[] {1, 2, 3}, get(tarball, Map.of()).body());
    assertArrayEquals(new byte[] {1, 2, 3}, get(tarball, Map.of()).body());
    assertEquals(1, mirror.hits("/npm/npmjs/lodash/-/lodash-4.17.21.tgz"));
  }

  @Test
  void anUpstream404IsAnsweredButNotCached() throws Exception {
    registry.answer(JAR, 404, "text/plain", "not here".getBytes(StandardCharsets.UTF_8));
    assertEquals(404, get("/artifacts/registry" + JAR, Map.of()).statusCode());
    assertEquals(404, get("/artifacts/registry" + JAR, Map.of()).statusCode());
    assertEquals(2, registry.hits(JAR));
    registry.answer(JAR, 200, "application/java-archive", new byte[] {9});
    assertArrayEquals(new byte[] {9}, get("/artifacts/registry" + JAR, Map.of()).body());
  }

  @Test
  void thereIsNoWritePathAndNoWayOutOfTheStore() throws Exception {
    for (String method : List.of("PUT", "POST", "DELETE", "PATCH")) {
      assertEquals(405, send(method, "/artifacts/registry" + JAR).statusCode(), method);
      assertEquals(405, send(method, "/artifacts/mirror/npm/npmjs/lodash").statusCode(), method);
    }
    for (String path :
        List.of(
            "/artifacts/registry/../../etc/passwd",
            "/artifacts/registry/a/../b.jar",
            "/artifacts/registry/a/%2e%2e/%2e%2e/b.jar",
            "/artifacts/registry//etc/passwd",
            "/artifacts/registry/a%2Fb/c.jar",
            "/artifacts/registry/a%2fb/c.jar",
            "/artifacts/registry/a\\b/c.jar",
            "/artifacts/mirror/a%5c..%5cb")) {
      assertEquals(400, raw("GET", path), path);
    }
    assertEquals(0, registry.total.get() + mirror.total.get(), "nothing reached an upstream");
    assertEquals(404, raw("GET", "/artifacts/elsewhere/x"));
  }

  @Test
  void readinessWithGitOffIsTheArtifactsPartAlone() throws Exception {
    tokenAvailable.set(false);
    proxy.start();
    HttpResponse<byte[]> unready = get("/ready", Map.of());
    assertEquals(503, unready.statusCode());
    assertTrue(new String(unready.body(), StandardCharsets.UTF_8).contains("token"));
    assertEquals(503, get("/ready/artifacts", Map.of()).statusCode());
    // Live regardless: the image's HEALTHCHECK reads /live, never a part's readiness.
    assertEquals(200, get("/live", Map.of()).statusCode());
    Map<String, String> env =
        Map.of(MirrorNodeSettings.BIND_ADDRESS, "127.0.0.1", MirrorNodeSettings.PORT, String.valueOf(port));
    assertEquals(
        Probe.LIVE,
        Probe.run(env::get, new java.io.PrintStream(java.io.OutputStream.nullOutputStream())));
    assertEquals(405, send("POST", "/live").statusCode());

    tokenAvailable.set(true);
    await(() -> get("/ready", Map.of()).statusCode() == 200);
    assertEquals(200, get("/ready/artifacts", Map.of()).statusCode());
    HttpResponse<byte[]> git = get("/ready/git", Map.of());
    assertEquals(503, git.statusCode());
    assertTrue(new String(git.body(), StandardCharsets.UTF_8).contains("off"));
    assertEquals(404, get("/git/p/r/info/refs?service=git-upload-pack", Map.of()).statusCode());
  }

  @Test
  void theProbeFailsWhenNothingServes() throws Exception {
    int closed;
    try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    Map<String, String> env =
        Map.of(MirrorNodeSettings.BIND_ADDRESS, "127.0.0.1", MirrorNodeSettings.PORT, String.valueOf(closed));
    assertEquals(
        Probe.NOT_LIVE,
        Probe.run(env::get, new java.io.PrintStream(java.io.OutputStream.nullOutputStream())));
  }

  @Test
  void withTheArtifactsPartOffArtifactsAre404AndReadyIsGitAlone() throws Exception {
    GitHttpServer gitOnly =
        new GitHttpServer(
            vertx,
            temp.resolve("data"),
            (project, name) -> Optional.empty(),
            new GitHttpServer.Readiness(() -> true, () -> null),
            null,
            null);
    int gitPort = listen(gitOnly);
    try {
      assertEquals(404, statusOn(gitPort, "/artifacts/registry" + JAR));
      assertEquals(200, statusOn(gitPort, "/ready"));
      assertEquals(200, statusOn(gitPort, "/ready/git"));
      assertEquals(503, statusOn(gitPort, "/ready/artifacts"));
      assertEquals(200, statusOn(gitPort, "/live"));
    } finally {
      gitOnly.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
    assertEquals(0, registry.total.get());
  }

  // --- helpers ------------------------------------------------------------------------------------

  private static int listen(GitHttpServer server) throws Exception {
    return server
        .listen(0, "127.0.0.1")
        .toCompletionStage()
        .toCompletableFuture()
        .get(10, TimeUnit.SECONDS)
        .actualPort();
  }

  private HttpResponse<byte[]> get(String path, Map<String, String> headers) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .GET();
    headers.forEach(request::header);
    return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private HttpResponse<byte[]> send(String method, String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .method(method, HttpRequest.BodyPublishers.ofString("x"))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  private int statusOn(int onPort, String path) throws Exception {
    return http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + onPort + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.discarding())
        .statusCode();
  }

  /** A request line exactly as written, which no URI class would let through unnormalised. */
  private int raw(String method, String target) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(
          (method + " " + target + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      InputStream in = socket.getInputStream();
      String status = new String(in.readNBytes(12), StandardCharsets.ISO_8859_1);
      return Integer.parseInt(status.substring(9, 12));
    }
  }

  @FunctionalInterface
  interface Check {
    boolean holds() throws Exception;
  }

  private static void await(Check check) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!check.holds()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("the condition did not hold within 30 s");
      }
      Thread.sleep(100);
    }
  }

  /** One upstream: fixed answers by raw path (and query), every request counted. */
  static final class Stub implements AutoCloseable {
    record Answer(int status, String type, byte[] body) {}

    final Map<String, Answer> answers = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    final Map<String, List<String>> authorizations = new ConcurrentHashMap<>();
    final AtomicInteger total = new AtomicInteger();
    volatile long delayMillis;
    private final HttpServer server;

    Stub() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(Executors.newCachedThreadPool());
      server.createContext("/", this::handle);
      server.start();
    }

    String origin() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void answer(String path, int status, String type, byte[] body) {
      answers.put(path, new Answer(status, type, body));
    }

    int hits(String path) {
      AtomicInteger count = hits.get(path);
      return count == null ? 0 : count.get();
    }

    List<String> authorizations(String path) {
      return authorizations.getOrDefault(path, List.of());
    }

    private void handle(HttpExchange exchange) throws IOException {
      String path = exchange.getRequestURI().getRawPath();
      total.incrementAndGet();
      hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
      authorizations
          .computeIfAbsent(path, p -> new CopyOnWriteArrayList<>())
          .add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
      if (delayMillis > 0) {
        try {
          Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      Answer answer = answers.getOrDefault(path, new Answer(404, "text/plain", new byte[0]));
      exchange.getResponseHeaders().add("Content-Type", answer.type());
      boolean head = "HEAD".equals(exchange.getRequestMethod());
      exchange.sendResponseHeaders(
          answer.status(), head || answer.body().length == 0 ? -1 : answer.body().length);
      if (!head && answer.body().length > 0) {
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(answer.body());
        }
      }
      exchange.close();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  @Test
  void theStoreKeepsItsTemporaryFilesHidden() throws Exception {
    ArtifactStore store = new ArtifactStore(temp.resolve("s"));
    store.prepare();
    Path tmp = store.temporary("registry", JAR);
    assertTrue(tmp.getFileName().toString().startsWith("."));
    assertFalse(store.hit("registry", JAR).isPresent());
    java.nio.file.Files.write(tmp, new byte[] {1});
    store.commit("registry", JAR, tmp, "application/java-archive");
    assertEquals("application/java-archive", store.hit("registry", JAR).orElseThrow().contentType());
  }
}
