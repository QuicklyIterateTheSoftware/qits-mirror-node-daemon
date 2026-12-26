package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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
 * The artifacts part against a stub upstream (qits-artifacts), wired through {@link GitHttpServer}
 * over loopback HTTP so the end-to-end byte path, headers, host rewrite and timeouts are all real.
 */
class ArtifactsProxyTest {

  static final String TOKEN = "node-mirror-token";
  static final String JAR = "/artifacts/maven/maven/eu/wohlben/qits/demo/1.2.3/demo-1.2.3.jar";
  static final String METADATA = "/artifacts/maven/maven/eu/wohlben/qits/demo/maven-metadata.xml";

  @TempDir Path temp;

  private Stub registry;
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
            GO_PREFIX,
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
            + registry.origin()
            + "/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz\",\"integrity\":\"sha512-ü\"}}}}";
    registry.answer(
        "/artifacts/npm/npmjs/lodash", 200, "application/json", packument.getBytes(StandardCharsets.UTF_8));
    registry.answer(
        "/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz",
        200,
        "application/octet-stream",
        new byte[] {1, 2, 3});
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
      HttpResponse<byte[]> lodash = get("/artifacts/registry/artifacts/npm/npmjs/lodash", Map.of());
      assertEquals(200, lodash.statusCode());
      String body = new String(lodash.body(), StandardCharsets.UTF_8);
      String local =
          "http://127.0.0.1:"
              + port
              + "/artifacts/registry/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz";
      assertTrue(body.contains("\"tarball\":\"" + local + "\""), body);
      assertTrue(body.contains("sha512-ü"), "UTF-8 passes through untouched: " + body);
      assertEquals(
          String.valueOf(lodash.body().length),
          lodash.headers().firstValue("Content-Length").orElseThrow());
    }
    assertEquals(2, registry.hits(METADATA));
    assertEquals(2, registry.hits("/artifacts/npm/npmjs/lodash"));

    // A scoped packument, its slash encoded as npm sends it, is forwarded verbatim and rewritten.
    HttpResponse<byte[]> angular = get("/artifacts/registry/artifacts/npm/npm/@qits%2fangular", Map.of());
    assertEquals(200, angular.statusCode());
    assertTrue(
        new String(angular.body(), StandardCharsets.UTF_8)
            .contains("http://127.0.0.1:" + port + "/artifacts/registry/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz"));

    // The rewritten tarball url comes through the cache.
    String tarball = "/artifacts/registry/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz";
    assertArrayEquals(new byte[] {1, 2, 3}, get(tarball, Map.of()).body());
    assertArrayEquals(new byte[] {1, 2, 3}, get(tarball, Map.of()).body());
    assertEquals(1, registry.hits("/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz"));
  }

  // --- picture baselines (qits-5367) -------------------------------------------------------------

  static final String BASELINES = "/artifacts/api/repositories/ci-baselines/blobs";

  private static String baselineOf(byte[] body) throws Exception {
    byte[] sha = java.security.MessageDigest.getInstance("SHA-256").digest(body);
    return BASELINES + "/" + java.util.HexFormat.of().formatHex(sha);
  }

  @Test
  void aBaselineBlobIsFetchedOnceAndItsJsonIsNeverRewritten() throws Exception {
    // As a forwarded answer its tarball url would change.
    byte[] body =
        ("{\"dist\":{\"tarball\":\"" + registry.origin() + NPMJS_TARBALL + "\"}}")
            .getBytes(StandardCharsets.UTF_8);
    String blob = baselineOf(body);
    registry.answer(blob, 200, "application/json", body);
    for (int i = 0; i < 2; i++) {
      HttpResponse<byte[]> answer = get("/artifacts/registry" + blob, Map.of());
      assertEquals(200, answer.statusCode());
      assertArrayEquals(body, answer.body());
      assertEquals("application/json", answer.headers().firstValue("Content-Type").orElseThrow());
    }
    assertEquals(1, registry.hits(blob));
    assertTrue(Files.exists(temp.resolve("artifacts/mirror" + blob)), "in the capped part");

    registry.answer(BASELINES, 200, "application/json", "[]".getBytes(StandardCharsets.UTF_8));
    get("/artifacts/registry" + BASELINES, Map.of());
    get("/artifacts/registry" + BASELINES, Map.of());
    assertEquals(2, registry.hits(BASELINES), "the list is forwarded");
  }

  @Test
  void aBaselineBlobWithOtherBytesThanItsNameSaysIsNotKept() throws Exception {
    byte[] picture = "a picture".getBytes(StandardCharsets.UTF_8);
    String blob = baselineOf(picture);
    registry.answer(blob, 200, "image/png", "a pixture".getBytes(StandardCharsets.UTF_8));
    assertEquals(502, get("/artifacts/registry" + blob, Map.of()).statusCode());
    registry.answer(blob, 200, "image/png", picture);
    assertArrayEquals(picture, get("/artifacts/registry" + blob, Map.of()).body());
  }

  // --- npm lockfile paths (qits-3294) ------------------------------------------------------------

  static final String NPMJS_TARBALL = "/artifacts/npm/npmjs/is-number/-/is-number-7.0.0.tgz";
  static final String HOSTED_TARBALL = "/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz";

  @Test
  void lockfileTarballPathsAreServedInBothShapesNpmSendsFromOneCache() throws Exception {
    byte[] isNumber = {1, 2, 3};
    byte[] angular = {4, 5, 6};
    registry.answer(NPMJS_TARBALL, 200, "application/octet-stream", isNumber);
    registry.answer(HOSTED_TARBALL, 200, "application/octet-stream", angular);
    proxy.start();

    // replace-registry-host=always against the routed default registry
    // http://<gw>:47380/artifacts/registry/artifacts/npm/npmjs/: npm 11 nests the lockfile path
    // under the registry's own path; older npm swaps the host alone.
    String nested = ArtifactsProxy.NPM_REGISTRY_ARTIFACTS;
    for (String path : List.of(nested + NPMJS_TARBALL, NPMJS_TARBALL, "/artifacts/registry" + NPMJS_TARBALL)) {
      HttpResponse<byte[]> answer = get(path, Map.of());
      assertEquals(200, answer.statusCode(), path);
      assertArrayEquals(isNumber, answer.body(), path);
    }
    for (String path :
        List.of(nested + HOSTED_TARBALL, HOSTED_TARBALL, "/artifacts/registry" + HOSTED_TARBALL)) {
      HttpResponse<byte[]> answer = get(path, Map.of());
      assertEquals(200, answer.statusCode(), path);
      assertArrayEquals(angular, answer.body(), path);
    }
    assertEquals(1, registry.hits(NPMJS_TARBALL), "one download for every shape");
    assertEquals(1, registry.hits(HOSTED_TARBALL), "one download for every shape");
    assertEquals(2, registry.total.get());

    // The lockfile paths are as read-only as the rest.
    for (String method : List.of("PUT", "POST", "DELETE")) {
      assertEquals(405, send(method, NPMJS_TARBALL).statusCode(), method);
      assertEquals(405, send(method, HOSTED_TARBALL).statusCode(), method);
      assertEquals(405, send(method, nested + HOSTED_TARBALL).statusCode(), method);
    }
    assertEquals(400, raw("GET", "/artifacts/npm/npmjs/a/../../../etc/passwd"));
    assertEquals(400, raw("GET", "/artifacts/npm/npm/%2e%2e/x.tgz"));
  }

  @Test
  void aLockfilePathShadowsNoPackageOfTheSameName() {
    String unified = ArtifactsProxy.NPM_REGISTRY_ARTIFACTS;
    // npmjs packages named npm and artifacts, through the routed registry, stay npmjs reads.
    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/npm/npmjs/npm"),
        ArtifactsProxy.route(unified + "/npm"));
    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/npm/npmjs/npm/-/npm-11.0.0.tgz"),
        ArtifactsProxy.route(unified + "/npm/-/npm-11.0.0.tgz"));
    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/npm/npmjs/artifacts/-/artifacts-1.0.0.tgz"),
        ArtifactsProxy.route(unified + "/artifacts/-/artifacts-1.0.0.tgz"));
    // The prefixed routes are what they always were, queries kept.
    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/maven/maven/x.jar?a=b"),
        ArtifactsProxy.route("/artifacts/registry/artifacts/maven/maven/x.jar?a=b"));
    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/npm/npmjs/lodash?write=true"),
        ArtifactsProxy.route("/artifacts/npm/npmjs/lodash?write=true"));
    assertEquals(null, ArtifactsProxy.route("/artifacts/mirror/npm/npmjs/lodash"));
    assertEquals(null, ArtifactsProxy.route("/npm/npmjs/lodash"));
    assertEquals(null, ArtifactsProxy.route("/artifacts/elsewhere/x"));
    assertEquals(null, ArtifactsProxy.route("/artifacts/maven/maven/x.jar"));
    assertEquals(null, ArtifactsProxy.route("/npm/other/x"));

    assertEquals(
        new ArtifactsProxy.Route("registry", "/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz"),
        ArtifactsProxy.route(unified + HOSTED_TARBALL));
    assertEquals(
        new ArtifactsProxy.Route("registry", NPMJS_TARBALL),
        ArtifactsProxy.route(unified + NPMJS_TARBALL));
  }

  @Test
  void sameOriginUpstreamsRewritePackumentsToTheRequestedPart() throws Exception {
    registry.answer(
        "/artifacts/npm/npm/@qits%2fangular",
        200,
        "application/vnd.npm.install-v1+json",
        ("{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\""
                + registry.origin()
                + "/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz\"}}}}")
            .getBytes(StandardCharsets.UTF_8));
    registry.answer(
        "/artifacts/npm/npmjs/lodash",
        200,
        "application/json",
        ("{\"versions\":{\"4.17.21\":{\"dist\":{\"tarball\":\""
                + registry.origin()
                + "/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz\"}}}}")
            .getBytes(StandardCharsets.UTF_8));
    TokenSource alwaysValid = () -> TOKEN;
    ArtifactsProxy sameOrigin =
        new ArtifactsProxy(
            vertx,
            new ArtifactStore(temp.resolve("same-origin")),
            registry.origin(),
            null,
            HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(),
            alwaysValid,
            Duration.ofSeconds(5));
    GitHttpServer sameOriginServer =
        new GitHttpServer(vertx, temp.resolve("same-origin-data"), null, null, sameOrigin, null);
    int sameOriginPort = listen(sameOriginServer);
    try {
      HttpResponse<String> scoped =
          http.send(
              HttpRequest.newBuilder(
                      URI.create(
                          "http://127.0.0.1:"
                              + sameOriginPort
                              + "/artifacts/registry/artifacts/npm/npm/@qits%2fangular"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, scoped.statusCode());
      assertTrue(
          scoped
              .body()
              .contains(
                  "http://127.0.0.1:"
                      + sameOriginPort
                      + "/artifacts/registry/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz"),
          scoped.body());

      HttpResponse<String> unscoped =
          http.send(
              HttpRequest.newBuilder(
                      URI.create(
                          "http://127.0.0.1:"
                              + sameOriginPort
                              + "/artifacts/registry/artifacts/npm/npmjs/lodash"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, unscoped.statusCode());
      assertTrue(
          unscoped
              .body()
              .contains(
                  "http://127.0.0.1:"
                      + sameOriginPort
                      + "/artifacts/registry/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz"),
          unscoped.body());
    } finally {
      sameOrigin.stop();
      sameOriginServer.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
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
      assertEquals(405, send(method, "/artifacts/registry/artifacts/npm/npmjs/lodash").statusCode(), method);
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
            "/artifacts/registry/a%5c..%5cb")) {
      assertEquals(400, raw("GET", path), path);
    }
    assertEquals(0, registry.total.get(), "nothing reached an upstream");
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
      assertEquals(404, statusOn(gitPort, NPMJS_TARBALL));
      assertEquals(404, statusOn(gitPort, HOSTED_TARBALL));
      assertEquals(200, statusOn(gitPort, "/ready"));
      assertEquals(200, statusOn(gitPort, "/ready/git"));
      assertEquals(503, statusOn(gitPort, "/ready/artifacts"));
      assertEquals(200, statusOn(gitPort, "/live"));
    } finally {
      gitOnly.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
    assertEquals(0, registry.total.get());
  }

  // --- Go (qits-3308) -----------------------------------------------------------------------------

  static final String GO_HOSTED = "/artifacts/go/go";
  static final String GO_CACHE = "/artifacts/go/golang";
  /** The platform's Go module prefix in this suite, {@code qits.<d>} for {@code example.org}. */
  static final String GO_PREFIX = "qits.example.org";
  static final String QITS_MODULE = GO_PREFIX + "/demo";
  static final String QITS_VERSION = "v0.20261204.81632";
  static final String LIB_MODULE = "example.com/lib";
  static final String LIB_VERSION = "v1.0.0";

  /** The node's GOPROXY as the runner routes a lease: hosted, then the proxy cache, then off. */
  private String nodeGoproxy() {
    String node = "http://127.0.0.1:" + port + "/artifacts/registry";
    return node + GO_HOSTED + "," + node + GO_CACHE + ",off";
  }

  /** {@code module}'s three version files at {@code version}, under {@code root} of {@code stub}. */
  private static void goModule(Stub stub, String root, String module, String version)
      throws IOException {
    String base = root + "/" + module + "/@v/" + version;
    String mod = "module " + module + "\n\ngo 1.24\n";
    stub.answer(
        base + ".info",
        200,
        "application/json",
        ("{\"Version\":\"" + version + "\",\"Time\":\"2026-12-04T08:16:32Z\"}")
            .getBytes(StandardCharsets.UTF_8));
    stub.answer(base + ".mod", 200, "text/plain", mod.getBytes(StandardCharsets.UTF_8));
    java.io.ByteArrayOutputStream zip = new java.io.ByteArrayOutputStream();
    try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(zip)) {
      String prefix = module + "@" + version + "/";
      out.putNextEntry(new java.util.zip.ZipEntry(prefix + "go.mod"));
      out.write(mod.getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
      out.putNextEntry(new java.util.zip.ZipEntry(prefix + "lib.go"));
      out.write("package lib\n".getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    stub.answer(base + ".zip", 200, "application/zip", zip.toByteArray());
  }

  @Test
  void goVersionFilesAreCachedWhileListLatestAndTheChecksumDatabaseAreForwarded()
      throws Exception {
    goModule(registry, GO_CACHE, LIB_MODULE, LIB_VERSION);
    String lib = GO_CACHE + "/" + LIB_MODULE + "/@v/";
    registry.answer(lib + "list", 200, "text/plain", "v1.0.0\n".getBytes(StandardCharsets.UTF_8));
    registry.answer(
        GO_CACHE + "/" + LIB_MODULE + "/@latest",
        200,
        "application/json",
        "{\"Version\":\"v1.0.0\"}".getBytes(StandardCharsets.UTF_8));
    String supported = GO_CACHE + "/sumdb/sum.golang.org/supported";
    registry.answer(supported, 200, "text/plain", new byte[0]);
    String branch = lib + "main.info";
    registry.answer(branch, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));

    for (int i = 0; i < 2; i++) {
      for (String file : List.of("info", "mod", "zip")) {
        HttpResponse<byte[]> answer =
            get("/artifacts/registry" + lib + LIB_VERSION + "." + file, Map.of("Authorization", "Bearer lease"));
        assertEquals(200, answer.statusCode(), file);
      }
      assertEquals(200, get("/artifacts/registry" + lib + "list", Map.of()).statusCode());
      assertEquals(200, get("/artifacts/registry" + GO_CACHE + "/" + LIB_MODULE + "/@latest", Map.of()).statusCode());
      assertEquals(200, get("/artifacts/registry" + supported, Map.of()).statusCode());
      assertEquals(200, get("/artifacts/registry" + branch, Map.of()).statusCode());
    }
    for (String file : List.of("info", "mod", "zip")) {
      assertEquals(1, registry.hits(lib + LIB_VERSION + "." + file), file + " is cached");
      assertEquals(List.of("Bearer " + TOKEN), registry.authorizations(lib + LIB_VERSION + "." + file));
    }
    assertEquals(2, registry.hits(lib + "list"));
    assertEquals(2, registry.hits(GO_CACHE + "/" + LIB_MODULE + "/@latest"));
    assertEquals(2, registry.hits(supported));
    assertEquals(2, registry.hits(branch), "a query's .info moves, so it is forwarded");
  }

  /**
   * The go command itself, through the node mirror as a routed lease names it: plain http, no
   * GOINSECURE. The platform's module is forwarded to the hosted path and cached; a third-party one
   * is answered 404 on the hosted path by the node itself (qits-3357), so go falls through to the
   * proxy cache and qits-artifacts is never asked about it. A second download into an empty module
   * cache sends no request upstream at all. Skipped on a host without go.
   */
  @Test
  void theGoCommandReadsThroughTheNodeMirrorAndASecondBuildNeedsNoUpstream() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(goPresent(), "no go command on this host");
    goModule(registry, GO_HOSTED, QITS_MODULE, QITS_VERSION);
    goModule(registry, GO_CACHE, LIB_MODULE, LIB_VERSION);

    goDownload(temp.resolve("gopath-1"));
    String qitsFiles = GO_HOSTED + "/" + QITS_MODULE + "/@v/" + QITS_VERSION;
    for (String file : List.of(".info", ".mod", ".zip")) {
      assertEquals(1, registry.hits(qitsFiles + file), "the platform's module is forwarded: " + file);
    }
    assertEquals(1, registry.hits(GO_CACHE + "/" + LIB_MODULE + "/@v/" + LIB_VERSION + ".zip"));
    assertEquals(0, registry.hits(GO_CACHE + "/" + QITS_MODULE + "/@v/" + QITS_VERSION + ".zip"));
    assertEquals(
        0,
        registry.hitsUnder(GO_HOSTED + "/" + LIB_MODULE + "/"),
        "the platform is never asked about a third-party module");

    int registryBefore = registry.total.get();
    goDownload(temp.resolve("gopath-2"));
    assertEquals(registryBefore, registry.total.get(), "a warm download asks qits-artifacts nothing");
  }

  /**
   * Every module form on the hosted path for a module outside the platform's prefix is a 404 from
   * the node, to GET and HEAD, without a request upstream (qits-3357). The same forms for a module
   * under the prefix, an escaped one included, are still forwarded; and so is everything else on
   * the registry part and every Go path on the proxy part.
   */
  @Test
  void hostedGoLookupsOutsideThePlatformPrefixAreAnswered404ByTheNode() throws Exception {
    String foreign = "/artifacts/registry" + GO_HOSTED + "/github.com/!burnt!sushi/toml";
    for (String form : List.of("/@v/list", "/@latest", "/@v/v1.4.0.info", "/@v/v1.4.0.mod", "/@v/v1.4.0.zip", "/@v/master.info")) {
      HttpResponse<byte[]> answer = get(foreign + form, Map.of());
      assertEquals(404, answer.statusCode(), form);
      assertEquals("text/plain; charset=utf-8", answer.headers().firstValue("Content-Type").orElse(""));
      assertTrue(
          new String(answer.body(), StandardCharsets.UTF_8).contains("github.com/BurntSushi/toml"),
          "the body names the unescaped module");
      assertEquals(404, statusOf("HEAD", foreign + form), "HEAD " + form);
    }
    assertEquals(0, registry.total.get(), "nothing reached qits-artifacts");

    String platform = GO_HOSTED + "/" + GO_PREFIX + "/!demo";
    for (String form : List.of("/@v/list", "/@latest", "/@v/v1.0.0.info", "/@v/v1.0.0.mod", "/@v/v1.0.0.zip")) {
      get("/artifacts/registry" + platform + form, Map.of());
      assertEquals(1, registry.hits(platform + form), "forwarded: " + form);
    }
    String sumdb = GO_HOSTED + "/sumdb/sum.golang.org/supported";
    get("/artifacts/registry" + sumdb, Map.of());
    assertEquals(1, registry.hits(sumdb), "the checksum database is forwarded");
    get("/artifacts/registry" + JAR, Map.of());
    assertEquals(1, registry.hits(JAR), "the rest of the registry part is unchanged");
    String proxied = GO_CACHE + "/github.com/!burnt!sushi/toml/@v/list";
    get("/artifacts/registry" + proxied, Map.of());
    assertEquals(1, registry.hits(proxied), "the proxy path is unchanged");
  }

  private void goDownload(Path gopath) throws Exception {
    java.nio.file.Files.createDirectories(gopath);
    ProcessBuilder builder =
        new ProcessBuilder(
                "go", "mod", "download", "-json",
                QITS_MODULE + "@" + QITS_VERSION, LIB_MODULE + "@" + LIB_VERSION)
            .directory(gopath.toFile())
            .redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.keySet().removeIf(key -> key.startsWith("GO"));
    env.put("GOPATH", gopath.toString());
    env.put("GOCACHE", gopath.resolve("cache").toString());
    env.put("GOFLAGS", "-modcacherw");
    env.put("GOPROXY", nodeGoproxy());
    env.put("GOSUMDB", "off");
    env.put("GOTOOLCHAIN", "local");
    env.put("GOENV", "off");
    env.put("HOME", gopath.toString());
    // Telemetry off before go starts, so no child process still writes while the test cleans up.
    Path config = gopath.resolve("config");
    java.nio.file.Files.createDirectories(config.resolve("go/telemetry"));
    java.nio.file.Files.writeString(config.resolve("go/telemetry/mode"), "off");
    env.put("XDG_CONFIG_HOME", config.toString());
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(120, TimeUnit.SECONDS), output);
    assertEquals(0, process.exitValue(), output);
    assertFalse(output.contains("\"Error\""), output);
  }

  private static boolean goPresent() {
    try {
      return new ProcessBuilder("go", "version").start().waitFor() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  // --- PyPI and Hugging Face (qits-4723) -----------------------------------------------------------

  /** Named like a Maven release, on a branch that moves. */
  static final String MODEL = "/artifacts/huggingface/hf/ns/model/resolve/main/onnx/1.0/onnx-1.0.json";

  @Test
  void aModelFileKeepsItsHeadersLengthAndBytesOnGetAndHead() throws Exception {
    byte[] body =
        ("{\"tarball\":\"" + registry.origin() + "/x.tgz\"}").getBytes(StandardCharsets.UTF_8);
    Map<String, String> sent =
        Map.of(
            "Content-Type", "application/json",
            "Content-Length", String.valueOf(body.length),
            "ETag", "\"abc\"",
            "Accept-Ranges", "bytes",
            "X-Repo-Commit", "0123abc",
            "X-Linked-Etag", "\"def\"",
            "X-Linked-Size", "652000000",
            "X-Error-Code", "EntryNotFound",
            "X-Error-Message", "Entry not found");
    registry.handlers.put(
        MODEL,
        exchange -> {
          sent.forEach(exchange.getResponseHeaders()::set);
          boolean head = "HEAD".equals(exchange.getRequestMethod());
          exchange.sendResponseHeaders(200, head ? -1 : body.length);
          if (!head) {
            exchange.getResponseBody().write(body);
          }
        });
    for (String method : List.of("GET", "HEAD")) {
      HttpResponse<byte[]> answer = send(method, "/artifacts/registry" + MODEL);
      assertEquals(200, answer.statusCode(), method);
      sent.forEach(
          (name, value) ->
              assertEquals(value, answer.headers().firstValue(name).orElse(null), method + " " + name));
      assertArrayEquals("GET".equals(method) ? body : new byte[0], answer.body());
      assertFalse(answer.headers().map().toString().contains(TOKEN));
    }
  }

  @Test
  void aPartOfAModelFileIsRelayedAndNeverStoredAsTheWhole() throws Exception {
    registry.handlers.put(
        MODEL,
        exchange -> {
          String range = exchange.getRequestHeaders().getFirst("Range");
          boolean part = "bytes=4-".equals(range) && "\"abc\"".equals(exchange.getRequestHeaders().getFirst("If-Range"));
          int status = range == null ? 200 : part ? 206 : 416;
          byte[] body = (status == 200 ? "whole file" : part ? "e file" : "no").getBytes(StandardCharsets.UTF_8);
          if (status != 200) {
            exchange.getResponseHeaders().set("Content-Range", part ? "bytes 4-9/10" : "bytes */10");
          }
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
        });
    HttpResponse<byte[]> part =
        get("/artifacts/registry" + MODEL, Map.of("Range", "bytes=4-", "If-Range", "\"abc\""));
    assertEquals(206, part.statusCode());
    assertEquals("bytes 4-9/10", part.headers().firstValue("Content-Range").orElseThrow());
    assertEquals("6", part.headers().firstValue("Content-Length").orElseThrow());
    assertEquals("e file", new String(part.body(), StandardCharsets.UTF_8));

    HttpResponse<byte[]> beyond = get("/artifacts/registry" + MODEL, Map.of("Range", "bytes=10-"));
    assertEquals(416, beyond.statusCode());
    assertEquals("bytes */10", beyond.headers().firstValue("Content-Range").orElseThrow());

    for (int i = 0; i < 2; i++) {
      HttpResponse<byte[]> whole = get("/artifacts/registry" + MODEL, Map.of());
      assertEquals(200, whole.statusCode());
      assertEquals("whole file", new String(whole.body(), StandardCharsets.UTF_8));
    }
    assertEquals(4, registry.hits(MODEL), "nothing is answered from the cache");
  }

  @Test
  void aRangeOfACacheableOrRewrittenPathIsStillAnsweredWithTheWholeFile() throws Exception {
    List<String> ranges = new CopyOnWriteArrayList<>();
    for (String path : List.of(JAR, "/artifacts/npm/npmjs/lodash")) {
      registry.handlers.put(
          path,
          exchange -> {
            ranges.add(String.valueOf(exchange.getRequestHeaders().getFirst("Range")));
            exchange.sendResponseHeaders(200, 5);
            exchange.getResponseBody().write("whole".getBytes(StandardCharsets.UTF_8));
          });
      for (int i = 0; i < 2; i++) {
        HttpResponse<byte[]> answer = get("/artifacts/registry" + path, Map.of("Range", "bytes=2-"));
        assertEquals(200, answer.statusCode(), path);
        assertEquals("whole", new String(answer.body(), StandardCharsets.UTF_8), path);
      }
    }
    assertEquals(List.of("null", "null", "null"), ranges, "one download of the jar, two packuments");
  }

  @Test
  void aPypiIndexIsAnsweredByTheAcceptOfEachRequest() throws Exception {
    // Shaped like the Maven release pypi-simple, and with the trailing slash pip sends.
    String index = "/artifacts/pypi/pypi/simple/pypi-simple-index/";
    registry.handlers.put(
        index,
        exchange -> {
          byte[] accept = exchange.getRequestHeaders().getFirst("Accept").getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", new String(accept, StandardCharsets.UTF_8));
          exchange.sendResponseHeaders(200, accept.length);
          exchange.getResponseBody().write(accept);
        });
    for (String accept : List.of("application/vnd.pypi.simple.v1+json", "text/html")) {
      HttpResponse<byte[]> answer =
          get("/artifacts/registry" + index, Map.of("Accept", accept, "Authorization", "Bearer lease-secret"));
      assertEquals(200, answer.statusCode());
      assertEquals(accept, answer.headers().firstValue("Content-Type").orElseThrow());
      assertEquals(accept, new String(answer.body(), StandardCharsets.UTF_8));
    }
    assertEquals(List.of("Bearer " + TOKEN, "Bearer " + TOKEN), registry.authorizations(index));
  }

  @Test
  void theNextPageOfAListingIsReadThroughTheMirror() throws Exception {
    String tree = "/artifacts/huggingface/hf/api/models/ns/model/tree/main";
    String next = tree + "?cursor=a%3D";
    String local = "http://127.0.0.1:" + port + "/artifacts/registry" + next;
    Map<String, String> links =
        Map.of(
            registry.origin() + next, local,
            next, local,
            "?cursor=a%3D", "?cursor=a%3D",
            "https://elsewhere.example" + next, "https://elsewhere.example" + next,
            "//elsewhere.example" + next, "//elsewhere.example" + next);
    for (Map.Entry<String, String> link : links.entrySet()) {
      registry.handlers.put(
          tree,
          exchange -> {
            exchange.getResponseHeaders().set("Link", "<" + link.getKey() + ">; rel=\"next\"");
            exchange.sendResponseHeaders(200, -1);
          });
      assertEquals(
          "<" + link.getValue() + ">; rel=\"next\"",
          get("/artifacts/registry" + tree, Map.of()).headers().firstValue("Link").orElseThrow());
    }
  }

  /** The whole takes longer than the timeout (5 s), which bounds only the gap between two bytes. */
  @Test
  void aModelFileIsStreamedAsItArrivesForLongerThanTheTimeout() throws Exception {
    CountDownLatch firstRead = new CountDownLatch(1);
    registry.handlers.put(
        MODEL,
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, 7);
          OutputStream out = exchange.getResponseBody();
          out.write('0');
          out.flush();
          try {
            if (!firstRead.await(4, TimeUnit.SECONDS)) {
              throw new IOException("the first byte did not reach the client");
            }
            for (int i = 1; i <= 6; i++) {
              Thread.sleep(1000);
              out.write('0' + i);
              out.flush();
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    try (InputStream body = open("/artifacts/registry" + MODEL).body()) {
      assertEquals('0', body.read());
      firstRead.countDown();
      assertEquals("123456", new String(body.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void aTransferThatBreaksUpstreamIsCutForTheClient() throws Exception {
    for (int length : new int[] {1000, 0}) { // 0: chunked
      registry.handlers.put(
          MODEL,
          exchange -> {
            exchange.sendResponseHeaders(200, length);
            exchange.getResponseBody().write(new byte[10]);
            exchange.getResponseBody().flush();
            throw new IOException("broken");
          });
      try (InputStream body = open("/artifacts/registry" + MODEL).body()) {
        assertThrows(IOException.class, body::readAllBytes, "length " + length);
      }
    }
    // Before the first byte the client can still be told.
    registry.handlers.put(
        MODEL,
        exchange -> {
          exchange.getResponseHeaders().set("ETag", "\"abc\"");
          exchange.sendResponseHeaders(200, 1000);
          exchange.getResponseBody().flush();
          throw new IOException("broken");
        });
    HttpResponse<byte[]> answer = get("/artifacts/registry" + MODEL, Map.of());
    assertEquals(502, answer.statusCode());
    assertTrue(answer.headers().firstValue("ETag").isEmpty());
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

  private HttpResponse<InputStream> open(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofInputStream());
  }

  private HttpResponse<byte[]> send(String method, String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .method(method, HttpRequest.BodyPublishers.ofString("x"))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  private int statusOf(String method, String path) throws Exception {
    return http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.discarding())
        .statusCode();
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
    /** Instead of an answer, for a path whose answer depends on the request or breaks. */
    final Map<String, HttpHandler> handlers = new ConcurrentHashMap<>();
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

    /** Every request whose path starts with {@code prefix}. */
    int hitsUnder(String prefix) {
      return hits.entrySet().stream()
          .filter(e -> e.getKey().startsWith(prefix))
          .mapToInt(e -> e.getValue().get())
          .sum();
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
          .add(String.join(", ", exchange.getRequestHeaders().getOrDefault("Authorization", List.of())));
      if (delayMillis > 0) {
        try {
          Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      HttpHandler handler = handlers.get(path);
      if (handler != null) {
        handler.handle(exchange);
        exchange.close();
        return;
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
