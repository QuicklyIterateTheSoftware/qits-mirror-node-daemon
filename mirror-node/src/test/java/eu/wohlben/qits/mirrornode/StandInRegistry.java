package eu.wohlben.qits.mirrornode;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The platform registry as the image cache meets it through the edge, on a loopback port of Vert.x:
 * every {@code /v2/} request without the minted bearer answers {@code 401} with a {@code Bearer}
 * challenge naming {@code /token} as its realm, and {@code /token} answers only HTTP Basic of the
 * node-mirror client. A second port is blob storage a redirect may send a blob to — another origin,
 * so a green test proves the bearer did not follow it there.
 *
 * <p>Objects are keyed by their upstream path below {@code /v2/}, {@code <name>/manifests/<ref>} or
 * {@code <name>/blobs/<digest>}, so one stand-in serves the registry ({@code /v2/r/…}) for both
 * hosted repositories and proxy mirrors (whose names begin with the slug). An object's bytes need not
 * be what its digest says: that is how a test makes an upstream lie.
 */
final class StandInRegistry implements AutoCloseable {

  static final String TOKEN = "registry-token-1";
  static final String CLIENT_ID = "node-mirror-client";
  static final String CLIENT_SECRET = "s3cret";

  /** One object: its bytes, its media type, how long to wait before answering, and where to. */
  record Item(String contentType, byte[] bytes, long delayMillis, boolean viaStorage) {}

  /** What the stand-in serves, by {@code <name>/(manifests|blobs)/<ref>}. Mutable from a test. */
  final Map<String, Item> objects = new ConcurrentHashMap<>();

  /** {@code METHOD path} of every authenticated {@code /v2/} request, in order. */
  final List<String> requests = new CopyOnWriteArrayList<>();

  /** The {@code Accept} of every authenticated manifest request. */
  final List<String> accepts = new CopyOnWriteArrayList<>();

  /** Every token request's query string. */
  final List<String> tokenRequests = new CopyOnWriteArrayList<>();

  /** The {@code Authorization} header (or {@code -}) of every storage request. */
  final List<String> storageAuthorizations = new CopyOnWriteArrayList<>();

  /**
   * Answer every authenticated {@code /v2/} request with this status when set, e.g. a 500; a 401
   * carries the challenge again, as the edge's does for a token it no longer takes.
   */
  volatile int failWith;

  private final AtomicInteger failures = new AtomicInteger();
  private volatile int failNextWith;
  private final AtomicInteger tokenFailures = new AtomicInteger();
  private volatile int failTokenNextWith;

  private final Vertx vertx;
  private final HttpServer server;
  private final HttpServer storage;

  StandInRegistry(Vertx vertx) throws Exception {
    this(vertx, 0, Map.of());
  }

  /**
   * On {@code port}, already serving {@code objects}: a test can start the registry where a cache
   * already looks for it, and its first request finds them.
   */
  StandInRegistry(Vertx vertx, int port, Map<String, Item> objects) throws Exception {
    this.vertx = vertx;
    this.objects.putAll(objects);
    this.server =
        vertx
            .createHttpServer()
            .requestHandler(this::onRequest)
            .listen(port, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    this.storage =
        vertx
            .createHttpServer()
            .requestHandler(this::onStorage)
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
  }

  String origin() {
    return "http://127.0.0.1:" + server.actualPort();
  }

  private String storageOrigin() {
    return "http://127.0.0.1:" + storage.actualPort();
  }

  /** Puts {@code bytes} under its true digest at {@code <name>/blobs/<digest>}; the digest. */
  String blob(String name, byte[] bytes) {
    String digest = digest(bytes);
    objects.put(name + "/blobs/" + digest, new Item("application/octet-stream", bytes, 0, false));
    return digest;
  }

  /** Puts a manifest under its digest and, when given, a tag; the digest. */
  String manifest(String name, String tag, String mediaType, String json) {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    String digest = digest(bytes);
    Item item = new Item(mediaType, bytes, 0, false);
    objects.put(name + "/manifests/" + digest, item);
    if (tag != null) {
      objects.put(name + "/manifests/" + tag, item);
    }
    return digest;
  }

  /** Answers the next {@code count} authenticated {@code /v2/} requests with {@code status}. */
  void failNext(int count, int status) {
    failNextWith = status;
    failures.set(count);
  }

  /** Answers the next {@code count} token requests with {@code status}. */
  void failTokenNext(int count, int status) {
    failTokenNextWith = status;
    tokenFailures.set(count);
  }

  /** How many authenticated requests asked for exactly {@code METHOD path}. */
  long count(String method, String path) {
    return requests.stream().filter(line -> line.equals(method + " " + path)).count();
  }

  static String digest(byte[] bytes) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  @Override
  public void close() throws Exception {
    server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    storage.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  private void onRequest(HttpServerRequest request) {
    String path = request.path();
    if ("/token".equals(path)) {
      token(request);
      return;
    }
    if (!path.startsWith("/v2/")) {
      request.response().setStatusCode(404).end();
      return;
    }
    String rest = path.substring("/v2/".length());
    if (!("Bearer " + TOKEN).equals(request.getHeader("Authorization"))) {
      challenge(request, rest);
      return;
    }
    requests.add(request.method() + " " + path);
    if (rest.contains("/manifests/")) {
      accepts.add(String.join(", ", request.headers().getAll("Accept")));
    }
    int fail = failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0 ? failNextWith : failWith;
    if (fail == 401) {
      challenge(request, rest);
      return;
    }
    if (fail != 0) {
      request.response().setStatusCode(fail).end("{\"errors\":[{\"code\":\"UNKNOWN\"}]}");
      return;
    }
    Item item = objects.get(rest);
    if (item == null) {
      request
          .response()
          .setStatusCode(404)
          .putHeader("Content-Type", "application/json")
          .end("{\"errors\":[{\"code\":\"MANIFEST_UNKNOWN\"}]}");
      return;
    }
    Runnable answer =
        () -> {
          if (item.viaStorage()) {
            String key = Base64.getUrlEncoder().withoutPadding().encodeToString(rest.getBytes());
            request
                .response()
                .setStatusCode(307)
                .putHeader("Location", storageOrigin() + "/storage/" + key)
                .end();
            return;
          }
          var response = request.response().putHeader("Content-Type", item.contentType());
          if (rest.contains("/manifests/")) {
            response.putHeader("Docker-Content-Digest", digest(item.bytes()));
          }
          if (request.method() == HttpMethod.HEAD) {
            response.putHeader("Content-Length", String.valueOf(item.bytes().length)).end();
          } else {
            response.end(Buffer.buffer(item.bytes()));
          }
        };
    if (item.delayMillis() > 0) {
      vertx.setTimer(item.delayMillis(), id -> answer.run());
    } else {
      answer.run();
    }
  }

  private void challenge(HttpServerRequest request, String rest) {
    int kind = Math.max(rest.indexOf("/manifests/"), rest.indexOf("/blobs/"));
    String name = kind < 0 ? rest : rest.substring(0, kind);
    request
        .response()
        .setStatusCode(401)
        .putHeader(
            "WWW-Authenticate",
            "Bearer realm=\""
                + origin()
                + "/token\",service=\"registry.test\",scope=\"repository:"
                + name
                + ":pull\"")
        .putHeader("Content-Type", "application/json")
        .end("{\"errors\":[{\"code\":\"UNAUTHORIZED\"}]}");
  }

  private void token(HttpServerRequest request) {
    tokenRequests.add(request.query() == null ? "" : request.query());
    if (tokenFailures.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
      request.response().setStatusCode(failTokenNextWith).end();
      return;
    }
    String basic =
        "Basic "
            + Base64.getEncoder()
                .encodeToString(
                    (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
    if (!basic.equals(request.getHeader("Authorization"))) {
      request.response().setStatusCode(401).end();
      return;
    }
    request
        .response()
        .putHeader("Content-Type", "application/json")
        .end(new JsonObject().put("token", TOKEN).put("expires_in", 300).encode());
  }

  private void onStorage(HttpServerRequest request) {
    String authorization = request.getHeader("Authorization");
    storageAuthorizations.add(authorization == null ? "-" : authorization);
    String key = request.path().substring("/storage/".length());
    Item item = objects.get(new String(Base64.getUrlDecoder().decode(key)));
    if (item == null) {
      request.response().setStatusCode(404).end();
      return;
    }
    request
        .response()
        .putHeader("Content-Type", "application/octet-stream")
        .end(Buffer.buffer(item.bytes()));
  }
}
