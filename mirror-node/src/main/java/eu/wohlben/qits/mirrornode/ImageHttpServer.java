package eu.wohlben.qits.mirrornode;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The image cache's listening surface (qits-3005): a read-only OCI distribution endpoint in front
 * of the platform registry and the platform image mirror, for the node's buildkitd. On a Vert.x
 * {@link HttpServer} of its own, beside {@link GitHttpServer}, on the build network's gateway.
 *
 * <p><b>Two upstreams, told apart by a path prefix</b>, because BuildKit's {@code mirrors} entries
 * may carry a path and that is the only thing a mirror entry can say:
 *
 * <ul>
 *   <li>{@code /v2/r/<name>/(manifests|blobs)/<ref>} → {@code <registryUrl>/v2/<name>/…}
 *   <li>{@code /v2/m/<slug>/<name>/(manifests|blobs)/<ref>} → {@code
 *       <imageMirrorUrl>/v2/<slug>/<name>/…}, any slug: the platform mirror decides which exist
 *       ({@code hub}, {@code quay}, {@code redhat} today), and an unknown one is its 404 to answer
 * </ul>
 *
 * <p><b>There is no write path.</b> {@code GET} and {@code HEAD} of a manifest or a blob, and of
 * {@code /v2/}, are all that is answered; every other method, uploads, {@code tags/list} and the
 * catalog are 405, whatever the path. BuildKit gives a mirror pull and resolve capability only, so
 * a push never comes here — and if one did, it is refused rather than forwarded.
 *
 * <p><b>Content-addressed things are served from disk once held</b> ({@link ImageStore}): blobs,
 * and manifests asked by digest. The fill streams upstream bytes to a temp file while hashing, and
 * only a sha256 equal to the digest asked for is kept. A blob above {@link #TEE_THRESHOLD} is
 * <em>teed</em> — its bytes go to the first client as they arrive, so a gigabyte layer does not
 * stall a build for the whole download — and a mismatch found at its end can then only reset that
 * connection (the client verifies the digest too, and retries); a manifest or a small blob is
 * filled first and a mismatch answered 502. Concurrent requests for one digest wait for the one
 * fill and are served from disk after it.
 *
 * <p><b>A tag is never answered from cache.</b> A manifest asked by tag always asks upstream, with
 * the client's {@code Accept} forwarded; the body answered is stored under its own digest and
 * served from there. If upstream fails, the client gets that failure, never a cached digest that
 * may be stale: a tag is the one thing here whose bytes can change.
 *
 * <p><b>Upstream refusals pass through</b> as the same status with an OCI error body, a connection
 * failure as 502: either way BuildKit falls through to its next mirror and, last, the origin — a
 * broken cache degrades to today's path, never to a failed build. Neither the upstream's {@code
 * WWW-Authenticate} nor any other header of a refusal is passed on: the cache asks no client for
 * credentials.
 *
 * <p>Every upstream exchange and every disk read runs on a worker thread; the event loop only
 * parses the request and writes what the worker hands it, waiting on Vert.x's write queue as {@link
 * GitHttpServer} does.
 */
final class ImageHttpServer {

  private static final Logger LOG = Logger.getLogger(ImageHttpServer.class);

  /**
   * A blob at most this large (by its upstream {@code Content-Length}) is filled before it is sent.
   */
  static final long TEE_THRESHOLD = 1024 * 1024;

  /**
   * The largest manifest accepted: twice the 4 MiB the distribution spec lets registries refuse.
   */
  static final long MAX_MANIFEST = 8L * 1024 * 1024;

  /** How long a request waits for another request's fill of the same digest. */
  static final long FILL_WAIT_MINUTES = 30;

  static final String API_VERSION_HEADER = "Docker-Distribution-API-Version";
  static final String DIGEST_HEADER = "Docker-Content-Digest";

  /** The OCI distribution spec's repository name grammar, slashes included. */
  static final Pattern NAME =
      Pattern.compile(
          "[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*)*");

  static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}");
  static final Pattern SHA256 = Pattern.compile("sha256:([a-f0-9]{64})");

  private static final Pattern REGISTRY_PATH =
      Pattern.compile("^/v2/r/(.+)/(manifests|blobs)/([^/]+)$");
  private static final Pattern MIRROR_PATH =
      Pattern.compile("^/v2/m/([a-z0-9-]+)/(.+)/(manifests|blobs)/([^/]+)$");
  private static final Pattern WRITE_OR_LISTING =
      Pattern.compile("^/v2/(?:_catalog|.+/blobs/uploads(?:/.*)?|.+/tags/list)$");

  /** What a manifest request asks for when the client names nothing. */
  private static final List<String> MANIFEST_TYPES =
      List.of(
          "application/vnd.oci.image.index.v1+json",
          "application/vnd.oci.image.manifest.v1+json",
          "application/vnd.docker.distribution.manifest.list.v2+json",
          "application/vnd.docker.distribution.manifest.v2+json");

  private static final int CHUNK = 64 * 1024;

  private final Vertx vertx;
  private final ImageStore store;
  private final RegistryUpstream upstream;
  private final String registryUrl;
  private final String imageMirrorUrl;
  private final Readiness readiness;
  private final ExecutorService workers =
      Executors.newCachedThreadPool(
          r -> Thread.ofPlatform().daemon().name("qits-mirror-node-images").unstarted(r));

  private volatile boolean bound;
  private HttpServer server;

  /**
   * @param readiness the readiness doors when this listener serves them (git is off), else null
   */
  ImageHttpServer(
      Vertx vertx,
      ImageStore store,
      RegistryUpstream upstream,
      String registryUrl,
      String imageMirrorUrl,
      Readiness readiness) {
    this.vertx = vertx;
    this.store = store;
    this.upstream = upstream;
    this.registryUrl = registryUrl;
    this.imageMirrorUrl = imageMirrorUrl;
    this.readiness = readiness;
  }

  Future<HttpServer> listen(int port, String host) {
    server = vertx.createHttpServer();
    return server
        .requestHandler(this::onRequest)
        .listen(port, host)
        .onSuccess(listening -> bound = true);
  }

  Future<Void> close() {
    bound = false;
    workers.shutdownNow();
    return server == null ? Future.succeededFuture() : server.close();
  }

  /** {@code /ready/images}: null once bound with a writable store, else why not. */
  String notReadyBecause() {
    if (!bound) {
      return "the image listener is not bound";
    }
    return store.writable() ? null : store.dir() + " is not writable";
  }

  /** One request's upstream: the base url and the name to ask it for. */
  private record Target(String base, String name, boolean manifest, String ref) {
    URI uri() {
      return URI.create(
          base + "/v2/" + name + "/" + (manifest ? "manifests" : "blobs") + "/" + ref);
    }

    String host() {
      return URI.create(base).getHost();
    }
  }

  // --- the event loop ----------------------------------------------------------------------------

  private void onRequest(HttpServerRequest request) {
    String path = request.path() == null ? "" : request.path();
    boolean read = request.method() == HttpMethod.GET || request.method() == HttpMethod.HEAD;
    if (readiness != null && Readiness.handles(path)) {
      if (!read) {
        plain(request, 405, "GET " + path + "\n");
      } else {
        Readiness.Answer answer = readiness.answer(path);
        plain(request, answer.status(), answer.body());
      }
      return;
    }
    if (!"/v2".equals(path) && !path.startsWith("/v2/")) {
      error(request, 404, "NAME_UNKNOWN", "this cache serves the registry API under /v2/ only");
      return;
    }
    if (!read) {
      error(request, 405, "UNSUPPORTED", "this cache is read-only: only GET and HEAD are served");
      return;
    }
    if ("/v2".equals(path) || "/v2/".equals(path)) {
      request
          .response()
          .putHeader(API_VERSION_HEADER, "registry/2.0")
          .putHeader("Content-Type", "application/json")
          .end(request.method() == HttpMethod.HEAD ? "" : "{}");
      return;
    }
    if (WRITE_OR_LISTING.matcher(path).matches()) {
      error(request, 405, "UNSUPPORTED", "this cache serves manifests and blobs, nothing else");
      return;
    }
    Target target;
    Matcher registry = REGISTRY_PATH.matcher(path);
    Matcher mirror = MIRROR_PATH.matcher(path);
    if (registry.matches()) {
      target = target(registryUrl, registry.group(1), registry.group(2), registry.group(3));
    } else if (path.startsWith("/v2/r/")) {
      error(request, 404, "NAME_UNKNOWN", "not a manifest or blob path");
      return;
    } else if (mirror.matches()) {
      target =
          target(
              imageMirrorUrl,
              mirror.group(1) + "/" + mirror.group(2),
              mirror.group(3),
              mirror.group(4));
    } else {
      error(request, 404, "NAME_UNKNOWN", "this cache serves /v2/r/ and /v2/m/<slug>/ only");
      return;
    }
    String nameOnly = registry.matches() ? registry.group(1) : mirror.group(2);
    if (!NAME.matcher(nameOnly).matches()) {
      error(request, 400, "NAME_INVALID", "not a repository name: " + nameOnly);
      return;
    }
    Matcher digest = SHA256.matcher(target.ref());
    if (!digest.matches() && (!target.manifest() || !TAG.matcher(target.ref()).matches())) {
      error(
          request,
          400,
          target.manifest() ? "MANIFEST_INVALID" : "DIGEST_INVALID",
          "not a sha256 digest" + (target.manifest() ? " or a tag" : "") + ": " + target.ref());
      return;
    }
    Exchange exchange = new Exchange(request, target, digest.matches() ? digest.group(1) : null);
    workers.execute(exchange::run);
  }

  private static Target target(String base, String name, String kind, String ref) {
    return new Target(base, name, "manifests".equals(kind), ref);
  }

  private static void plain(HttpServerRequest request, int status, String body) {
    request
        .response()
        .setStatusCode(status)
        .putHeader("Content-Type", "text/plain; charset=utf-8")
        .end(request.method() == HttpMethod.HEAD ? "" : body);
  }

  private static void error(HttpServerRequest request, int status, String code, String message) {
    HttpServerResponse response = request.response();
    response
        .setStatusCode(status)
        .putHeader(API_VERSION_HEADER, "registry/2.0")
        .putHeader("Content-Type", "application/json");
    response.end(request.method() == HttpMethod.HEAD ? "" : errorBody(code, message));
  }

  static String errorBody(String code, String message) {
    return new JsonObject()
        .put(
            "errors",
            new JsonArray().add(new JsonObject().put("code", code).put("message", message)))
        .encode();
  }

  /** The OCI error code for an upstream status passed through. */
  private static String codeFor(int status, boolean manifest) {
    return switch (status) {
      case 401 -> "UNAUTHORIZED";
      case 403 -> "DENIED";
      case 404 -> manifest ? "MANIFEST_UNKNOWN" : "BLOB_UNKNOWN";
      case 429 -> "TOOMANYREQUESTS";
      default -> "UNKNOWN";
    };
  }

  // --- one request, on a worker ------------------------------------------------------------------

  /** One manifest or blob request: created on the event loop, run on a worker. */
  private final class Exchange {
    private final HttpServerRequest request;
    private final HttpServerResponse response;
    private final Context context;
    private final Target target;
    private final String hex;
    private final boolean head;
    private final AtomicBoolean clientGone = new AtomicBoolean();

    Exchange(HttpServerRequest request, Target target, String hex) {
      this.request = request;
      this.response = request.response();
      this.context = vertx.getOrCreateContext();
      this.target = target;
      this.hex = hex;
      this.head = request.method() == HttpMethod.HEAD;
      response.closeHandler(v -> clientGone.set(true));
      response.exceptionHandler(e -> clientGone.set(true));
    }

    void run() {
      try {
        if (hex == null) {
          tag();
        } else {
          digest(true);
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        failOrReset(503, "the cache is stopping");
      } catch (RuntimeException | IOException unexpected) {
        LOG.warnf("%s %s failed: %s", request.method(), request.path(), describe(unexpected));
        failOrReset(502, "the cache failed: " + describe(unexpected));
      }
    }

    // --- by digest: from disk, or one fill -------------------------------------------------------

    /** A blob, or a manifest by digest; {@code mayFill} false once a fill has been waited for. */
    private void digest(boolean mayFill) throws IOException, InterruptedException {
      if (serveHeld()) {
        return;
      }
      if (head) {
        passHead();
        return;
      }
      if (!mayFill) {
        answerError(502, "UNKNOWN", "the fill of sha256:" + hex + " left nothing held");
        return;
      }
      ImageStore.Begun begun = store.begin(hex);
      if (begun.running() != null) {
        ImageStore.Outcome outcome = await(begun.running());
        if (outcome.held()) {
          digest(false);
        } else {
          answerError(
              outcome.status(), codeFor(outcome.status(), target.manifest()), outcome.reason());
        }
        return;
      }
      fill(begun.fill());
    }

    /** Sends the held entry from disk, pinned until sent; false when it is not held. */
    private boolean serveHeld() throws IOException {
      store.pin(hex);
      boolean sending = false;
      try {
        Optional<ImageStore.Held> held = store.held(hex);
        // A digest filled as a blob carries no media type; asked as a manifest it is filled again.
        if (held.isEmpty() || (target.manifest() && held.get().mediaType() == null)) {
          return false;
        }
        store.read(hex);
        // From here the pin is sendHeld's to release, whatever happens.
        sending = true;
        sendHeld(held.get());
        return true;
      } finally {
        if (!sending) {
          store.unpin(hex);
        }
      }
    }

    private void sendHeld(ImageStore.Held held) throws IOException {
      AtomicBoolean released = new AtomicBoolean();
      Runnable release =
          () -> {
            if (released.compareAndSet(false, true)) {
              store.unpin(hex);
            }
          };
      try {
        sendHeldOnContext(held, release);
      } catch (IOException | RuntimeException e) {
        release.run();
        throw e;
      }
    }

    private void sendHeldOnContext(ImageStore.Held held, Runnable release) throws IOException {
      onContextAndWait(
          () -> {
            if (clientGone.get()) {
              release.run();
              return;
            }
            response
                .putHeader(API_VERSION_HEADER, "registry/2.0")
                .putHeader(
                    "Content-Type",
                    held.mediaType() == null ? "application/octet-stream" : held.mediaType())
                .putHeader(DIGEST_HEADER, "sha256:" + hex);
            response.closeHandler(v -> release.run());
            if (head) {
              response.putHeader("Content-Length", String.valueOf(held.size()));
              response.end();
              release.run();
            } else {
              response.sendFile(held.file().toString()).onComplete(done -> release.run());
            }
          });
    }

    /** {@code HEAD} of a digest not held: upstream's answer, with nothing filled. */
    private void passHead() throws IOException, InterruptedException {
      HttpResponse<InputStream> answer = ask("HEAD");
      if (answer == null) {
        return;
      }
      answer.body().close();
      if (!ok(answer)) {
        passError(answer.statusCode());
        return;
      }
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put(
          "Content-Type",
          answer.headers().firstValue("Content-Type").orElse("application/octet-stream"));
      answer
          .headers()
          .firstValue("Content-Length")
          .ifPresent(v -> headers.put("Content-Length", v));
      headers.put(DIGEST_HEADER, "sha256:" + hex);
      answerHead(200, headers);
    }

    /**
     * The leader's fill: upstream to a temp file, hashed, kept only when it is the digest asked.
     */
    private void fill(ImageStore.Fill fill) throws IOException, InterruptedException {
      long started = System.nanoTime();
      HttpResponse<InputStream> answer;
      try {
        answer = upstream.send("GET", target.uri(), acceptHeaders());
      } catch (IOException e) {
        LOG.warnf("GET %s from %s failed: %s", target.ref(), target.host(), describe(e));
        fill.abandon(502, "upstream " + target.host() + " failed: " + describe(e));
        answerError(502, "UNKNOWN", "upstream " + target.host() + " failed: " + describe(e));
        return;
      }
      if (!ok(answer)) {
        answer.body().close();
        int status = answer.statusCode();
        fill.abandon(status, "upstream " + target.host() + " answered " + status);
        passError(status);
        return;
      }
      long length = answer.headers().firstValueAsLong("Content-Length").orElse(-1);
      String mediaType = target.manifest() ? manifestType(answer) : null;
      if (target.manifest() && length > MAX_MANIFEST) {
        answer.body().close();
        fill.abandon(502, "a manifest over " + MAX_MANIFEST + " bytes");
        answerError(502, "MANIFEST_INVALID", "upstream answered a manifest over " + MAX_MANIFEST);
        return;
      }
      if (target.manifest() || (length >= 0 && length <= TEE_THRESHOLD)) {
        long size;
        String got;
        try (InputStream body = answer.body();
            OutputStream file = Files.newOutputStream(fill.temp)) {
          MessageDigest sha = sha256();
          size = copy(body, file, sha, target.manifest() ? MAX_MANIFEST : Long.MAX_VALUE, null);
          got = HexFormat.of().formatHex(sha.digest());
        } catch (IOException e) {
          fill.abandon(502, "the fill from " + target.host() + " failed: " + describe(e));
          answerError(502, "UNKNOWN", "the fill from " + target.host() + " failed");
          return;
        }
        if (!hex.equals(got)) {
          mismatch(fill, got);
          answerError(502, "DIGEST_INVALID", "upstream answered bytes that are not sha256:" + hex);
          return;
        }
        // Pinned across the commit: its eviction pass must not take the entry it just made, even
        // one larger than the whole cap, before this request has sent it.
        store.pin(hex);
        try {
          fill.commit(mediaType);
          filled(hex, size, started);
          digest(false);
        } finally {
          store.unpin(hex);
        }
        return;
      }
      tee(fill, answer, length, started);
    }

    /** A large blob: to the temp file and to this client at once. */
    private void tee(
        ImageStore.Fill fill, HttpResponse<InputStream> answer, long length, long started)
        throws IOException {
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Content-Type", "application/octet-stream");
      headers.put(DIGEST_HEADER, "sha256:" + hex);
      if (length >= 0) {
        headers.put("Content-Length", String.valueOf(length));
      }
      AtomicBoolean writing = new AtomicBoolean(true);
      onContextAndWait(
          () -> {
            if (clientGone.get()) {
              writing.set(false);
              return;
            }
            response.setStatusCode(200).putHeader(API_VERSION_HEADER, "registry/2.0");
            headers.forEach(response::putHeader);
            if (length < 0) {
              response.setChunked(true);
            }
          });
      long size;
      String got;
      try (InputStream body = answer.body();
          OutputStream file = Files.newOutputStream(fill.temp)) {
        MessageDigest sha = sha256();
        size =
            copy(
                body,
                file,
                sha,
                Long.MAX_VALUE,
                chunk -> {
                  // A client that went away does not stop the fill: the next build wants the layer.
                  if (writing.get() && !write(chunk)) {
                    writing.set(false);
                  }
                });
        got = HexFormat.of().formatHex(sha.digest());
      } catch (IOException e) {
        fill.abandon(502, "the fill from " + target.host() + " failed: " + describe(e));
        LOG.warnf("the fill of sha256:%s from %s failed: %s", hex, target.host(), describe(e));
        onContext(this::resetIfOpen);
        return;
      }
      if (!hex.equals(got)) {
        mismatch(fill, got);
        // The head and the bytes are gone already; only the connection can still say "wrong".
        onContext(this::resetIfOpen);
        return;
      }
      fill.commit(null);
      filled(hex, size, started);
      onContext(
          () -> {
            if (!clientGone.get()) {
              response.end();
            }
          });
    }

    private void mismatch(ImageStore.Fill fill, String got) {
      fill.abandon(502, "upstream " + target.host() + " answered bytes that are not sha256:" + hex);
      LOG.warnf(
          "discarded a fill of sha256:%s from %s: its bytes are sha256:%s",
          hex, target.host(), got);
    }

    // --- by tag: always upstream -----------------------------------------------------------------

    private void tag() throws IOException, InterruptedException {
      long started = System.nanoTime();
      HttpResponse<InputStream> answer = ask(head ? "HEAD" : "GET");
      if (answer == null) {
        return;
      }
      if (!ok(answer)) {
        answer.body().close();
        passError(answer.statusCode());
        return;
      }
      Optional<String> answered = answer.headers().firstValue(DIGEST_HEADER);
      if (head) {
        answer.body().close();
        Matcher digest = SHA256.matcher(answered.orElse(""));
        if (digest.matches()) {
          String tagged = digest.group(1);
          store.pin(tagged);
          try {
            Optional<ImageStore.Held> held = store.held(tagged);
            if (held.isPresent() && held.get().mediaType() != null) {
              store.read(tagged);
              answerHead(
                  200,
                  Map.of(
                      "Content-Type",
                      held.get().mediaType(),
                      "Content-Length",
                      String.valueOf(held.get().size()),
                      DIGEST_HEADER,
                      "sha256:" + tagged));
              return;
            }
          } finally {
            store.unpin(tagged);
          }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", manifestType(answer));
        answer
            .headers()
            .firstValue("Content-Length")
            .ifPresent(v -> headers.put("Content-Length", v));
        answered.ifPresent(v -> headers.put(DIGEST_HEADER, v));
        answerHead(200, headers);
        return;
      }
      String mediaType = manifestType(answer);
      byte[] body;
      try (InputStream in = answer.body()) {
        body = in.readNBytes((int) MAX_MANIFEST + 1);
      }
      if (body.length > MAX_MANIFEST) {
        answerError(502, "MANIFEST_INVALID", "upstream answered a manifest over " + MAX_MANIFEST);
        return;
      }
      String tagged = HexFormat.of().formatHex(sha256().digest(body));
      if (answered.isPresent()
          && answered.get().startsWith("sha256:")
          && !answered.get().equals("sha256:" + tagged)) {
        LOG.warnf(
            "upstream %s named %s for %s:%s but its bytes are sha256:%s; not stored",
            target.host(), answered.get(), target.name(), target.ref(), tagged);
        answerError(502, "DIGEST_INVALID", "upstream's digest does not match its manifest");
        return;
      }
      store.pin(tagged);
      try {
        Optional<ImageStore.Held> held = store.held(tagged);
        if (held.isEmpty() || held.get().mediaType() == null) {
          ImageStore.Begun begun = store.begin(tagged);
          if (begun.fill() != null) {
            Files.write(begun.fill().temp, body);
            begun.fill().commit(mediaType);
            filled(tagged, body.length, started);
          } else {
            await(begun.running());
          }
          held = store.held(tagged);
        }
        if (held.isPresent() && held.get().mediaType() != null) {
          store.read(tagged);
        }
      } finally {
        store.unpin(tagged);
      }
      // The body upstream just answered is the one sent, byte for byte the stored one.
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Content-Type", mediaType);
      headers.put(DIGEST_HEADER, "sha256:" + tagged);
      answerBody(200, headers, Buffer.buffer(body));
    }

    // --- upstream --------------------------------------------------------------------------------

    /** {@code method} upstream; null after a connection failure, which is answered 502 here. */
    private HttpResponse<InputStream> ask(String method) throws InterruptedException, IOException {
      try {
        return upstream.send(method, target.uri(), acceptHeaders());
      } catch (IOException e) {
        LOG.warnf("%s %s from %s failed: %s", method, target.ref(), target.host(), describe(e));
        answerError(502, "UNKNOWN", "upstream " + target.host() + " failed: " + describe(e));
        return null;
      }
    }

    private Map<String, List<String>> acceptHeaders() {
      if (!target.manifest()) {
        return Map.of();
      }
      List<String> accept = request.headers().getAll("Accept");
      return Map.of(
          "Accept", accept.isEmpty() ? List.of(String.join(", ", MANIFEST_TYPES)) : accept);
    }

    private String manifestType(HttpResponse<InputStream> answer) {
      return answer
          .headers()
          .firstValue("Content-Type")
          .map(type -> type.split(";", 2)[0].strip())
          .filter(type -> !type.isEmpty())
          .orElse("application/vnd.oci.image.manifest.v1+json");
    }

    private void passError(int status) throws IOException {
      answerError(
          status,
          codeFor(status, target.manifest()),
          "upstream " + target.host() + " answered " + status);
    }

    private void filled(String digest, long size, long started) {
      LOG.infof(
          "filled sha256:%s from %s (%d bytes in %d ms)",
          digest, target.host(), size, (System.nanoTime() - started) / 1_000_000);
    }

    private ImageStore.Outcome await(CompletableFuture<ImageStore.Outcome> running)
        throws InterruptedException {
      try {
        return running.get(FILL_WAIT_MINUTES, TimeUnit.MINUTES);
      } catch (ExecutionException | TimeoutException e) {
        return new ImageStore.Outcome(false, 502, "another request's fill did not end");
      }
    }

    // --- the response, from a worker -------------------------------------------------------------

    private void answerError(int status, String code, String message) throws IOException {
      Map<String, String> headers = Map.of("Content-Type", "application/json");
      answerBody(status, headers, Buffer.buffer(errorBody(code, message)));
    }

    private void answerHead(int status, Map<String, String> headers) throws IOException {
      onContextAndWait(
          () -> {
            if (clientGone.get() || response.headWritten()) {
              return;
            }
            response.setStatusCode(status).putHeader(API_VERSION_HEADER, "registry/2.0");
            headers.forEach(response::putHeader);
            response.end();
          });
    }

    private void answerBody(int status, Map<String, String> headers, Buffer body)
        throws IOException {
      onContextAndWait(
          () -> {
            if (clientGone.get() || response.headWritten()) {
              return;
            }
            response.setStatusCode(status).putHeader(API_VERSION_HEADER, "registry/2.0");
            headers.forEach(response::putHeader);
            if (head) {
              response.putHeader("Content-Length", String.valueOf(body.length()));
              response.end();
            } else {
              response.end(body);
            }
          });
    }

    private void failOrReset(int status, String message) {
      onContext(
          () -> {
            if (clientGone.get()) {
              return;
            }
            if (!response.headWritten()) {
              response
                  .setStatusCode(status)
                  .putHeader(API_VERSION_HEADER, "registry/2.0")
                  .putHeader("Content-Type", "application/json")
                  .end(head ? "" : errorBody("UNKNOWN", message));
            } else {
              response.reset();
            }
          });
    }

    private void resetIfOpen() {
      if (!clientGone.get() && !response.closed()) {
        response.reset();
      }
    }

    /** One chunk to the client; false once the client is gone or stopped reading for 10 minutes. */
    private boolean write(Buffer chunk) {
      CompletableFuture<Void> room = new CompletableFuture<>();
      onContext(
          () -> {
            if (clientGone.get()) {
              room.completeExceptionally(new IOException("the client went away"));
              return;
            }
            response.write(chunk);
            if (response.writeQueueFull()) {
              response.drainHandler(v -> room.complete(null));
              response.closeHandler(
                  v -> {
                    clientGone.set(true);
                    room.completeExceptionally(new IOException("the client went away"));
                  });
            } else {
              room.complete(null);
            }
          });
      try {
        room.get(10, TimeUnit.MINUTES);
        return true;
      } catch (ExecutionException | TimeoutException e) {
        return false;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    private void onContextAndWait(Runnable action) throws IOException {
      CompletableFuture<Void> done = new CompletableFuture<>();
      onContext(
          () -> {
            try {
              action.run();
              done.complete(null);
            } catch (RuntimeException e) {
              done.completeExceptionally(e);
            }
          });
      try {
        done.get(1, TimeUnit.MINUTES);
      } catch (ExecutionException e) {
        throw new IOException(describe(e.getCause()), e.getCause());
      } catch (TimeoutException e) {
        throw new IOException("the event loop did not run the response for a minute");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted");
      }
    }

    private void onContext(Runnable action) {
      context.runOnContext(v -> action.run());
    }
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** What each chunk read is also handed to while it is copied. */
  @FunctionalInterface
  private interface ChunkSink {
    void accept(Buffer chunk);
  }

  /** {@code in} to {@code out} and the digest, at most {@code max} bytes; the count. */
  private static long copy(
      InputStream in, OutputStream out, MessageDigest sha, long max, ChunkSink tee)
      throws IOException {
    byte[] buffer = new byte[CHUNK];
    long total = 0;
    int read;
    while ((read = in.read(buffer)) >= 0) {
      if (read == 0) {
        continue;
      }
      total += read;
      if (total > max) {
        throw new IOException("the answer is over " + max + " bytes");
      }
      out.write(buffer, 0, read);
      sha.update(buffer, 0, read);
      if (tee != null) {
        tee.accept(Buffer.buffer(java.util.Arrays.copyOf(buffer, read)));
      }
    }
    return total;
  }

  private static boolean ok(HttpResponse<?> answer) {
    return answer.statusCode() >= 200 && answer.statusCode() < 300;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is mandatory on every JVM", impossible);
    }
  }

  private static String describe(Throwable e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }
}
