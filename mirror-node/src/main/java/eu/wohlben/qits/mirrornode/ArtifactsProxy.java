package eu.wohlben.qits.mirrornode;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The artifacts part (qits-3004): a read-only, pull-through cache of qits-artifacts ({@code
 * /artifacts/registry/…}) and qits-mirror ({@code /artifacts/mirror/…}) for the leases of one node.
 *
 * <p><b>Verbatim.</b> {@code /artifacts/<part><path>?<query>} is asked as {@code
 * <upstream><path>?<query>}, with the commissioned client's bearer ({@link TokenSource}), so one
 * prefix covers maven, npm, go and any repository added upstream later. The lease's own {@code
 * Authorization} (Maven settings send one) is never read: never forwarded, never logged. Only GET
 * and HEAD exist; anything else is 405, so there is no write path at all.
 *
 * <p><b>Cached: an upstream 200 to a GET of an immutable file</b> ({@link ArtifactPaths}). A miss is
 * downloaded once — concurrent requests for the same path wait for that one download — to a
 * temporary file, renamed into place ({@link ArtifactStore}), and then served from disk like every
 * later hit. Download-then-serve rather than tee: the first reader waits for the whole file, but a
 * partial download can never reach a client as a whole one, and every waiter is served the same
 * way. Everything else is forwarded, streamed, every time; a forwarded JSON 200 has its npm tarball
 * urls pointed back at this mirror ({@link PackumentRewriter}).
 *
 * <p><b>PyPI and Hugging Face are relayed</b> (qits-4723, {@link ArtifactPaths#relayed}): never
 * cached and no body rewritten, so {@code Range} is forwarded for them, and only for them. A
 * cacheable path is downloaded and stored whole, and a packument's offsets change when it is
 * rewritten; there a {@code Range} is ignored and the answer is the whole file.
 *
 * <p><b>Go lookups the platform cannot answer</b> (qits-3357): go asks the hosted path first for
 * every module file and falls through on a 404. A lookup on the registry part for a module outside
 * the platform's prefix is answered 404 here, without a round trip ({@link
 * ArtifactPaths#foreignGoModule}); with no prefix configured it is forwarded.
 *
 * <p><b>Upstream down</b>: a hit is served regardless; a miss or a forwarded path answers 502, so the
 * client's own retry applies. Connect, first-byte and idle read are each bounded by {@code timeout}
 * (30 s): the 30-minute stall qits-3025 measured must not happen here.
 *
 * <p>Outbound is {@code java.net.http}, as for the token and the listing — no new native surface.
 */
final class ArtifactsProxy {

  private static final Logger LOG = Logger.getLogger(ArtifactsProxy.class);

  static final String PREFIX = "/artifacts/";
  static final Duration TIMEOUT = Duration.ofSeconds(30);

  /**
   * How often the {@code mirror/} part is walked regardless of fills: a fill past the cap trims at
   * once, so this only corrects the running estimate (a file replaced, an operator's delete).
   */
  static final Duration TRIM_INTERVAL = Duration.ofHours(1);

  /** The largest forwarded JSON body that is buffered to rewrite; larger ones pass unmodified. */
  static final int MAX_REWRITE = 32 * 1024 * 1024;

  /** How many such bodies are held at once: two of them stay well inside the 512 MiB container. */
  private static final int REWRITES = 2;

  /** An upstream's non-200 body kept for the waiters of a single-flight miss. */
  private static final int MAX_ERROR_BODY = 64 * 1024;

  private static final int CHUNK = 64 * 1024;

  private static final List<String> RESPONSE_HEADERS =
      List.of(
          "Content-Type",
          "ETag",
          "Last-Modified",
          "Location",
          "Cache-Control",
          "Accept-Ranges",
          "Content-Range",
          "Link",
          "X-Repo-Commit",
          "X-Linked-Etag",
          "X-Linked-Size",
          "X-Error-Code",
          "X-Error-Message");

  private static final Pattern HOST =
      Pattern.compile("[A-Za-z0-9.-]+(:\\d{1,5})?|\\[[0-9A-Fa-f:.]+\\](:\\d{1,5})?");

  private final Vertx vertx;
  private final ArtifactStore store;
  private final Map<String, String> upstreams;
  private final String goModulePrefix;
  private final HttpClient http;
  private final TokenSource bearer;
  private final Duration timeout;
  private final ExecutorService workers =
      Executors.newCachedThreadPool(
          r -> Thread.ofPlatform().daemon().name("qits-mirror-node-artifacts").unstarted(r));
  private final ScheduledExecutorService timers =
      Executors.newSingleThreadScheduledExecutor(
          r -> Thread.ofPlatform().daemon().name("qits-mirror-node-artifacts-timer").unstarted(r));
  /**
   * The {@code mirror/} cap's trims (qits-3672), one at a time: at start, every {@link
   * #TRIM_INTERVAL}, and after a fill takes the part past its cap.
   */
  private final ScheduledExecutorService trimmer =
      Executors.newSingleThreadScheduledExecutor(
          r -> Thread.ofPlatform().daemon().name("qits-mirror-node-artifacts-trim").unstarted(r));

  private final AtomicBoolean trimQueued = new AtomicBoolean();
  private volatile boolean firstTrimLogged;
  private final Map<String, CompletableFuture<Outcome>> downloads = new ConcurrentHashMap<>();
  private final Semaphore rewrites = new Semaphore(REWRITES);

  private volatile boolean tokenObtained;
  private volatile String tokenProblem = "no token has been obtained yet";
  private volatile boolean stopped;

  /**
   * @param registryUrl qits-artifacts' origin, no trailing slash
   * @param mirrorUrl qits-mirror's origin, no trailing slash
   * @param goModulePrefix the platform's Go module prefix, {@code qits.<d>}: a hosted Go lookup for
   *     a module outside it is answered 404 here ({@link ArtifactPaths#foreignGoModule}); null
   *     forwards every lookup, as before qits-3357
   */
  ArtifactsProxy(
      Vertx vertx,
      ArtifactStore store,
      String registryUrl,
      String goModulePrefix,
      HttpClient http,
      TokenSource bearer,
      Duration timeout) {
    this.vertx = vertx;
    this.store = store;
    Map<String, String> byPart = new LinkedHashMap<>();
    byPart.put("registry", registryUrl);
    this.upstreams = Map.copyOf(byPart);
    this.goModulePrefix = goModulePrefix;
    this.http = http;
    this.bearer = bearer;
    this.timeout = timeout;
  }

  /**
   * The client this part dials with: 30 s to connect, redirects answered to the lease as they are.
   * It speaks HTTP/1.1, never the HTTP/2 the JDK would negotiate over TLS: HTTP/2 multiplexes every
   * request to a host onto one connection, and a TCP connection through the gateway carries only
   * ~0.6 MB/s, so concurrent blob fetches would share that one cap. HTTP/1.1 opens one connection
   * per concurrent request, and they add up (qits-5360).
   */
  static HttpClient client() {
    return HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
  }

  /** The store's directories, then a token in the background until one is obtained. */
  void start() throws IOException {
    store.prepare();
    trimmer.scheduleWithFixedDelay(
        this::trim, 0, TRIM_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    Thread.ofPlatform().daemon().name("qits-mirror-node-artifacts-token").start(this::firstToken);
  }

  void stop() {
    stopped = true;
    workers.shutdownNow();
    timers.shutdownNow();
    trimmer.shutdownNow();
  }

  private void firstToken() {
    long backoff = 1000;
    while (!stopped) {
      try {
        bearer.token();
        tokenObtained = true;
        LOG.info("artifacts: a token was obtained; the cache is ready once its directory is writable");
        return;
      } catch (IOException e) {
        tokenProblem = "no token yet: " + e.getMessage();
        LOG.warnf("artifacts: no token yet (%s); trying again in %d s", e.getMessage(), backoff / 1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        Thread.sleep(backoff);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      backoff = Math.min(backoff * 2, 30_000);
    }
  }

  boolean ready() {
    return tokenObtained && store.writable();
  }

  /** Why {@link #ready()} is false; null when ready. */
  String notReadyBecause() {
    if (!tokenObtained) {
      return tokenProblem;
    }
    return store.writable() ? null : "the artifacts directory " + store.root() + " is not writable";
  }

  // --- the request --------------------------------------------------------------------------------

  /** A request under {@code /artifacts/}, on the event loop. */
  void handle(HttpServerRequest request) {
    HttpMethod method = request.method();
    if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
      request.response().putHeader("Allow", "GET, HEAD");
      plain(request, 405, "the artifacts mirror is read-only: GET and HEAD only\n");
      return;
    }
    Route route = route(request.uri());
    String base = route == null ? null : upstreams.get(route.part());
    if (base == null) {
      plain(request, 404, "no such artifacts upstream: /artifacts/registry/ or /artifacts/mirror/\n");
      return;
    }
    String part = route.part();
    String pathAndQuery = route.pathAndQuery();
    int q = pathAndQuery.indexOf('?');
    String path = q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
    String query = q < 0 ? null : pathAndQuery.substring(q + 1);
    String refusal = ArtifactPaths.refusal(path);
    if (refusal != null) {
      plain(request, 400, refusal + "\n");
      return;
    }
    if ("registry".equals(part)) {
      String foreign = ArtifactPaths.foreignGoModule(path, goModulePrefix);
      if (foreign != null) {
        // What qits-artifacts answers too: go falls through to its next GOPROXY entry on a 404.
        plain(
            request,
            404,
            "not found: "
                + foreign
                + " is not under the platform's module prefix "
                + goModulePrefix
                + "\n");
        return;
      }
    }
    URI upstream;
    try {
      upstream = URI.create(base + pathAndQuery);
    } catch (IllegalArgumentException malformed) {
      plain(request, 400, "not a forwardable url\n");
      return;
    }
    boolean head = method == HttpMethod.HEAD;
    if (ArtifactPaths.classify(path, query != null) == ArtifactPaths.Kind.CACHE) {
      if (serveCached(request, part, path)) {
        return;
      }
      if (!head) {
        miss(request, part, path, upstream);
        return;
      }
    }
    Context context = vertx.getOrCreateContext();
    String host = host(request);
    Map<String, String> headers = forwardedHeaders(request, ArtifactPaths.relayed(path));
    Forward forward = new Forward(request, context, part, upstream, headers, host);
    workers.execute(forward::run);
  }

  /** Which upstream a request is for, and the path (with its query) asked of it. */
  record Route(String part, String pathAndQuery) {}

  /** qits-artifacts' npm repositories: what a lockfile's {@code registry.qits} urls start with. */
  static final String HOSTED_NPM = "/artifacts/npm/";

  /** The unified node's npm proxy path, when {@code QITS_NPM_PROXY_URL} uses {@code registry}. */
  static final String NPM_REGISTRY_ARTIFACTS = PREFIX + "registry" + HOSTED_NPM + "npmjs";

  /**
   * The upstream and path a request URI names, or null for none.
   *
   * <p>{@code /artifacts/<part><path>} asks {@code <part>}'s upstream for {@code <path>}. Besides
   * that, <b>an npm lockfile's own path</b> (qits-3294): {@code npm ci} fetches every tarball from
   * the lockfile's {@code resolved} url, which names the platform hosts, and the only way to send it
   * here instead is npm's {@code replace-registry-host=always}, which moves every such url onto the
   * DEFAULT registry's host — {@code @qits} tarballs included — keeping the lockfile's path. Older
   * npm swaps the host alone ({@code /npm/npmjs/…}, {@code /artifacts/npm/…} at the root); npm 11
   * puts the path under the registry's own path besides ({@code /artifacts/mirror/npm/npmjs/npm/
   * npmjs/…}, {@code /artifacts/mirror/npm/npmjs/artifacts/npm/…}, or under {@code
   * /artifacts/registry/artifacts/npm/npmjs/…}). Both shapes are answered, from
   * the upstream the path names and under the same store key as the prefixed route. Neither shape
   * is a url npmjs or qits-artifacts serves under that registry path, so nothing else is shadowed.
   */
  static Route route(String uri) {
    if (uri == null) {
      return null;
    }
    String reg = NPM_REGISTRY_ARTIFACTS + "/";
    if (uri.startsWith(reg)) {
      Route nested = lockfile(uri.substring(reg.length() - 1));
      if (nested != null) {
        return nested;
      }
    }
    Route root = lockfile(uri);
    if (root != null) {
      return root;
    }
    if (!uri.startsWith(PREFIX)) {
      return null;
    }
    String afterPrefix = uri.substring(PREFIX.length());
    int slash = afterPrefix.indexOf('/');
    String part = slash < 0 ? afterPrefix : afterPrefix.substring(0, slash);
    int partQuery = part.indexOf('?');
    if (partQuery >= 0) {
      part = part.substring(0, partQuery);
    }
    if (!"registry".equals(part)) {
      return null;
    }
    return new Route(part, slash < 0 ? "" : afterPrefix.substring(slash));
  }

  /** A lockfile's own path: which platform host it names, by its path alone. */
  private static Route lockfile(String pathAndQuery) {
    if (pathAndQuery.startsWith(HOSTED_NPM)) {
      return new Route("registry", pathAndQuery);
    }
    return null;
  }

  /**
   * Serves {@code path} of {@code upstream} from disk when it is there, false when it is not. The file
   * is pinned from before it is looked up until it is sent, so the inventory sync (qits-3020) never
   * deletes it under a request.
   */
  private boolean serveCached(HttpServerRequest request, String upstream, String path) {
    String part = ArtifactPaths.storedIn(upstream, path);
    store.pin(part, path);
    Optional<ArtifactStore.Hit> hit = store.hit(part, path);
    if (hit.isEmpty()) {
      store.unpin(part, path);
      return false;
    }
    store.read(part, hit.get());
    serve(request, hit.get(), () -> store.unpin(part, path));
    return true;
  }

  /**
   * A cached file: its stored type, its size, and on GET its bytes from disk; {@code sent} runs
   * once the answer is done with the file.
   */
  private void serve(HttpServerRequest request, ArtifactStore.Hit hit, Runnable sent) {
    HttpServerResponse response = request.response();
    if (response.closed()) {
      sent.run();
      return;
    }
    response
        .setStatusCode(200)
        .putHeader(
            "Content-Type", hit.contentType() == null ? "application/octet-stream" : hit.contentType());
    if (request.method() == HttpMethod.HEAD) {
      response.putHeader("Content-Length", Long.toString(hit.size())).end();
      sent.run();
    } else {
      response
          .sendFile(hit.file().toString())
          .onComplete(done -> sent.run())
          .onFailure(
              e -> {
                if (!response.headWritten()) {
                  plain(request, 502, "the cached file could not be read; try again\n");
                } else {
                  response.reset();
                }
              });
    }
  }

  /** A cacheable GET that is not on disk: one download for every request asking meanwhile. */
  private void miss(HttpServerRequest request, String part, String path, URI upstream) {
    Context context = vertx.getOrCreateContext();
    String key = part + path;
    CompletableFuture<Outcome> mine = new CompletableFuture<>();
    CompletableFuture<Outcome> running = downloads.putIfAbsent(key, mine);
    if (running == null) {
      running = mine;
      workers.execute(
          () -> {
            Outcome outcome;
            try {
              outcome = download(part, path, upstream);
            } catch (RuntimeException e) {
              outcome = new Failed(e.toString());
            } finally {
              downloads.remove(key, mine);
            }
            mine.complete(outcome);
          });
    }
    running.whenComplete(
        (outcome, error) ->
            context.runOnContext(
                v -> {
                  Outcome result = error != null ? new Failed(error.toString()) : outcome;
                  switch (result) {
                    case Stored stored -> {
                      if (!serveCached(request, part, path)) {
                        plain(request, 502, "the cached file vanished; try again\n");
                      }
                    }
                    case Answered answered -> answer(request, answered);
                    case Uncached uncached ->
                        workers.execute(
                            new Forward(
                                    request,
                                    context,
                                    part,
                                    upstream,
                                    forwardedHeaders(request, false),
                                    host(request))
                                ::run);
                    case Failed failed ->
                        plain(request, 502, "the upstream could not be reached: " + failed.why() + "\n");
                  }
                }));
  }

  /** What a download ended in, for the leader and every waiter alike. */
  private sealed interface Outcome permits Stored, Answered, Uncached, Failed {}

  private record Stored() implements Outcome {}

  /** A non-200 from upstream, answered to every waiter as it came. */
  private record Answered(int status, Map<String, String> headers, byte[] body) implements Outcome {}

  /** The upstream answered 200 but the disk would not take it: each request forwards itself. */
  private record Uncached() implements Outcome {}

  private record Failed(String why) implements Outcome {}

  /** The download, pinned for its whole length: a file being filled is never removed (qits-3020). */
  private Outcome download(String from, String path, URI upstream) {
    String part = ArtifactPaths.storedIn(from, path);
    store.pin(part, path);
    try {
      return fill(part, path, upstream);
    } finally {
      store.unpin(part, path);
    }
  }

  private Outcome fill(String part, String path, URI upstream) {
    if (store.hit(part, path).isPresent()) {
      return new Stored();
    }
    long started = System.nanoTime();
    HttpResponse<InputStream> response;
    try {
      response = open(upstream, "GET", Map.of("Accept", "*/*"));
    } catch (IOException e) {
      LOG.warnf("artifacts: %s/%s: the upstream could not be reached (%s)", part, path, e.getMessage());
      return new Failed(describe(e));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Failed("the mirror is stopping");
    }
    if (response.statusCode() != 200) {
      try (InputStream body = response.body()) {
        byte[] bytes = body.readNBytes(MAX_ERROR_BODY);
        LOG.debugf("artifacts: %s%s answered %d upstream, not cached", part, path, response.statusCode());
        return new Answered(response.statusCode(), kept(response), bytes);
      } catch (IOException e) {
        return new Failed(describe(e));
      }
    }
    String contentType = response.headers().firstValue("Content-Type").orElse(null);
    long expected = response.headers().firstValueAsLong("Content-Length").orElse(-1);
    Path temporary = null;
    try (Guarded body = guard(response.body())) {
      try {
        temporary = store.temporary(part, path);
      } catch (IOException e) {
        LOG.warnf("artifacts: %s%s cannot be stored (%s); forwarding", part, path, e.getMessage());
        return new Uncached();
      }
      String digest = ArtifactPaths.baselineDigest(path);
      MessageDigest sha = ImageHttpServer.sha256();
      long written;
      try (OutputStream out = Files.newOutputStream(temporary)) {
        written = copy(body, digest == null ? out : new DigestOutputStream(out, sha));
      }
      if (expected >= 0 && written != expected) {
        throw new IOException("the upstream sent " + written + " of " + expected + " bytes");
      }
      String got = HexFormat.of().formatHex(sha.digest());
      if (digest != null && !got.equals(digest)) {
        throw new IOException("the upstream sent bytes whose sha256 is " + got);
      }
      store.commit(part, path, temporary, contentType);
      temporary = null;
      if (store.mirrorOverCap()) {
        requestTrim();
      }
      LOG.infof(
          "artifacts: cached %s%s (%d bytes) in %d ms",
          part, path, written, (System.nanoTime() - started) / 1_000_000);
      return new Stored();
    } catch (IOException e) {
      LOG.warnf("artifacts: %s%s: the download failed (%s)", part, path, e.getMessage());
      return new Failed(describe(e));
    } finally {
      if (temporary != null) {
        try {
          Files.deleteIfExists(temporary);
        } catch (IOException ignored) {
          // A stray hidden temporary file is never served; a reset removes it with the volume.
        }
      }
    }
  }

  /** One more trim after whatever runs now; folded when one is already queued. */
  private void requestTrim() {
    if (trimQueued.compareAndSet(false, true)) {
      try {
        trimmer.execute(this::trim);
      } catch (java.util.concurrent.RejectedExecutionException stopping) {
        trimQueued.set(false);
      }
    }
  }

  /** One {@link ArtifactStore#trimMirror}, logged once when it evicted, never thrown. */
  private void trim() {
    trimQueued.set(false);
    try {
      ArtifactStore.Trim trim = store.trimMirror();
      if (trim.evicted() > 0 || trim.heldAfter() > store.mirrorMaxBytes()) {
        LOG.infof(
            "artifacts: the mirror part held %d bytes over its %d cap; evicted %d"
                + " least-recently-read files (%d bytes), kept %d in use; it holds %d bytes",
            trim.heldBefore(),
            store.mirrorMaxBytes(),
            trim.evicted(),
            trim.evictedBytes(),
            trim.busy(),
            trim.heldAfter());
      } else if (!firstTrimLogged) {
        LOG.infof(
            "artifacts: the mirror part holds %d bytes of its %d cap",
            trim.heldAfter(), store.mirrorMaxBytes());
      }
      firstTrimLogged = true;
    } catch (IOException | RuntimeException e) {
      LOG.warnf("artifacts: the mirror part could not be trimmed (%s)", e.getMessage());
    }
  }

  private static long copy(InputStream in, OutputStream out) throws IOException {
    byte[] buffer = new byte[CHUNK];
    long total = 0;
    int read;
    while ((read = in.read(buffer)) >= 0) {
      out.write(buffer, 0, read);
      total += read;
    }
    return total;
  }

  /** One forwarded request, streamed, on a worker thread. */
  private final class Forward {
    private final HttpServerRequest request;
    private final HttpServerResponse response;
    private final Context context;
    private final String part;
    private final URI upstream;
    private final Map<String, String> headers;
    private final String host;
    private final AtomicBoolean clientGone = new AtomicBoolean();
    private volatile Guarded body;

    Forward(
        HttpServerRequest request,
        Context context,
        String part,
        URI upstream,
        Map<String, String> headers,
        String host) {
      this.request = request;
      this.response = request.response();
      this.context = context;
      this.part = part;
      this.upstream = upstream;
      this.headers = headers;
      this.host = host;
      // Constructed on the request's context, so the handlers are set before anything is written.
      response.closeHandler(x -> gone());
      response.exceptionHandler(x -> gone());
    }

    private void gone() {
      clientGone.set(true);
      Guarded open = body;
      if (open != null) {
        open.abort();
      }
    }

    void run() {
      boolean head = request.method() == HttpMethod.HEAD;
      HttpResponse<InputStream> answer;
      try {
        answer = open(upstream, head ? "HEAD" : "GET", headers);
      } catch (IOException e) {
        onContext(() -> plain(request, 502, "the upstream could not be reached: " + describe(e) + "\n"));
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        onContext(() -> plain(request, 503, "the mirror is stopping\n"));
        return;
      }
      int status = answer.statusCode();
      Map<String, String> kept = kept(answer);
      try (Guarded in = guard(answer.body())) {
        body = in;
        if (clientGone.get()) {
          return;
        }
        boolean hostKnown = host != null && HOST.matcher(host).matches();
        if (hostKnown) {
          kept.computeIfPresent("Link", (name, link) -> localLink(link));
        }
        String type = kept.getOrDefault("Content-Type", "");
        boolean json =
            type.toLowerCase(Locale.ROOT).contains("json")
                && !ArtifactPaths.relayed(upstream.getRawPath());
        if (head) {
          if (!json) {
            answer.headers().firstValue("Content-Length").ifPresent(l -> kept.put("Content-Length", l));
          }
          onContextAndWait(() -> start(status, kept, false, true));
          return;
        }
        byte[] prefix = new byte[0];
        if (status == 200 && json && hostKnown) {
          if (rewrites.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            try {
              byte[] whole = in.readNBytes(MAX_REWRITE + 1);
              if (whole.length <= MAX_REWRITE) {
                byte[] rewritten = rewriter(host, part).rewrite(whole);
                kept.put("Content-Length", Integer.toString(rewritten.length));
                Buffer all = Buffer.buffer(rewritten);
                onContextAndWait(
                    () -> {
                      if (!clientGone.get()) {
                        start(status, kept, false, false);
                        response.end(all);
                      }
                    });
                return;
              }
              LOG.warnf(
                  "artifacts: %s is over %d bytes; forwarded without rewriting its tarball urls",
                  upstream.getPath(), MAX_REWRITE);
              prefix = whole;
            } finally {
              rewrites.release();
            }
          }
        }
        boolean length = prefix.length == 0;
        if (length) {
          answer.headers().firstValue("Content-Length").ifPresent(l -> kept.put("Content-Length", l));
        }
        boolean chunked = !kept.containsKey("Content-Length") && status != 204 && status != 304;
        onContextAndWait(() -> start(status, kept, chunked, false));
        if (prefix.length > 0) {
          write(Buffer.buffer(prefix));
        }
        byte[] buffer = new byte[CHUNK];
        int read;
        while ((read = in.read(buffer)) >= 0) {
          if (read > 0) {
            write(Buffer.buffer(Arrays.copyOf(buffer, read)));
            in.touch();
          }
        }
        onContextAndWait(
            () -> {
              if (!clientGone.get()) {
                response.end();
              }
            });
      } catch (IOException | RuntimeException e) {
        if (!clientGone.get()) {
          LOG.warnf("artifacts: %s ended early: %s", upstream.getPath(), e.getMessage());
        }
        onContext(
            () -> {
              if (clientGone.get()) {
                return;
              }
              if (!response.headWritten()) {
                // start() may have set the upstream's headers, its Content-Length among them.
                response.headers().clear();
                plain(request, 502, "the upstream failed: " + describe(e) + "\n");
              } else {
                response.reset();
              }
            });
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        onContext(response::reset);
      }
    }

    /**
     * The targets of a {@code Link} header on this mirror: the upstream names itself, or only a path
     * that lacks the mirror's prefix.
     */
    private String localLink(String link) {
      return link.replaceAll(
          "<(" + Pattern.quote(upstreams.get(part)) + ")?(/[^/>][^>]*>)",
          "<http://" + host + PREFIX + part + "$2");
    }

    private void start(int status, Map<String, String> kept, boolean chunked, boolean end) {
      if (clientGone.get() || response.headWritten()) {
        return;
      }
      response.setStatusCode(status);
      kept.forEach(response::putHeader);
      if (chunked) {
        response.setChunked(true);
      }
      if (end) {
        response.end();
      }
    }

    private void write(Buffer chunk) throws IOException {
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
            } else {
              room.complete(null);
            }
          });
      await(room);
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
      await(done);
    }

    private void await(CompletableFuture<Void> future) throws IOException {
      try {
        future.get(10, TimeUnit.MINUTES);
      } catch (ExecutionException e) {
        throw new IOException(e.getCause().getMessage(), e.getCause());
      } catch (TimeoutException e) {
        throw new IOException("the client read nothing for 10 minutes");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted");
      }
    }

    private void onContext(Runnable action) {
      context.runOnContext(v -> action.run());
    }
  }

  /**
   * The address the lease used for this mirror — the HTTP/1.1 {@code Host} header or HTTP/2's {@code
   * :authority} — which is what its rewritten tarball urls must name.
   */
  private static String host(HttpServerRequest request) {
    io.vertx.core.net.HostAndPort authority = request.authority();
    if (authority == null || authority.host() == null) {
      return null;
    }
    return authority.port() > 0 ? authority.host() + ":" + authority.port() : authority.host();
  }

  private PackumentRewriter rewriter(String host, String preferredPart) {
    Map<String, String> local = new LinkedHashMap<>();
    upstreams.forEach(
        (p, origin) -> {
          if (!p.equals(preferredPart)) {
            local.put(origin, "http://" + host + PREFIX + p);
          }
        });
    String preferredOrigin = upstreams.get(preferredPart);
    if (preferredOrigin != null) {
      local.put(preferredOrigin, "http://" + host + PREFIX + preferredPart);
    }
    return new PackumentRewriter(local);
  }

  /** The upstream request: the bearer, once more with a fresh one after a 401. */
  private HttpResponse<InputStream> open(URI upstream, String method, Map<String, String> headers)
      throws IOException, InterruptedException {
    for (int attempt = 0; ; attempt++) {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(upstream)
              .timeout(timeout)
              .method(method, HttpRequest.BodyPublishers.noBody())
              .header("Authorization", "Bearer " + bearer.token())
              .header("User-Agent", MirrorNodeBinary.NAME + "/" + MirrorNodeBinary.VERSION);
      headers.forEach(builder::header);
      HttpResponse<InputStream> response =
          http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
      if (response.statusCode() != 401 || attempt > 0) {
        return response;
      }
      response.body().close();
      bearer.invalidate();
    }
  }

  /**
   * What of the lease's request reaches upstream: what it accepts (npm asks for the abbreviated
   * packument this way) and, on a forwarded path, its conditional headers; with {@code ranges} also
   * the part it asks for. Never {@code Authorization}, never {@code Accept-Encoding} (bodies are
   * relayed and rewritten as they come).
   */
  private static Map<String, String> forwardedHeaders(HttpServerRequest request, boolean ranges) {
    Map<String, String> headers = new LinkedHashMap<>();
    List<String> names =
        ranges
            ? List.of("Accept", "If-None-Match", "If-Modified-Since", "Range", "If-Range")
            : List.of("Accept", "If-None-Match", "If-Modified-Since");
    for (String name : names) {
      String value = request.getHeader(name);
      if (value != null && !value.isBlank() && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
        headers.put(name, value);
      }
    }
    return headers;
  }

  private static Map<String, String> kept(HttpResponse<?> response) {
    Map<String, String> kept = new LinkedHashMap<>();
    for (String name : RESPONSE_HEADERS) {
      response.headers().firstValue(name).ifPresent(value -> kept.put(name, value));
    }
    return kept;
  }

  private static void answer(HttpServerRequest request, Answered answered) {
    HttpServerResponse response = request.response();
    if (response.closed()) {
      return;
    }
    response.setStatusCode(answered.status());
    answered.headers().forEach(response::putHeader);
    response.end(Buffer.buffer(answered.body()));
  }

  static void plain(HttpServerRequest request, int status, String body) {
    HttpServerResponse response = request.response();
    if (response.closed() || response.headWritten()) {
      return;
    }
    response
        .setStatusCode(status)
        .putHeader("Content-Type", "text/plain; charset=utf-8")
        .end(request.method() == HttpMethod.HEAD ? "" : body);
  }

  private static String describe(Exception e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }

  private Guarded guard(InputStream in) {
    return new Guarded(in, timers, timeout);
  }

  /**
   * An upstream body with an idle bound: {@code java.net.http} bounds the wait for the headers
   * ({@link HttpRequest.Builder#timeout}) but not a body that stops arriving, which is the stall
   * qits-3025 measured. Closing the stream from the timer wakes a blocked read.
   */
  static final class Guarded extends FilterInputStream {
    private final Duration idle;
    private final ScheduledFuture<?> check;
    private volatile long last = System.nanoTime();
    private volatile boolean timedOut;

    Guarded(InputStream in, ScheduledExecutorService timers, Duration idle) {
      super(in);
      this.idle = idle;
      long period = Math.max(10, Math.min(1000, idle.toMillis() / 10));
      this.check = timers.scheduleAtFixedRate(this::check, period, period, TimeUnit.MILLISECONDS);
    }

    private void check() {
      if (System.nanoTime() - last > idle.toNanos()) {
        timedOut = true;
        abort();
      }
    }

    /** Progress on the other side (a write to the lease), which is not idleness upstream. */
    void touch() {
      last = System.nanoTime();
    }

    void abort() {
      check.cancel(false);
      try {
        in.close();
      } catch (IOException ignored) {
        // Closing is all that is wanted.
      }
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int read = read(one, 0, 1);
      return read < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int read;
      try {
        read = in.read(b, off, len);
      } catch (IOException e) {
        throw timedOut ? idleFailure() : e;
      }
      if (timedOut) {
        throw idleFailure();
      }
      last = System.nanoTime();
      return read;
    }

    private IOException idleFailure() {
      return new IOException("the upstream sent nothing for " + idle.toSeconds() + " s");
    }

    @Override
    public void close() throws IOException {
      check.cancel(false);
      super.close();
    }
  }
}
