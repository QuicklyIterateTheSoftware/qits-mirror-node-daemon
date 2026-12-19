package eu.wohlben.qits.mirrornode;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The mirror's one listening surface: smart HTTP, read-only, through {@code git http-backend}, and
 * {@code /ready}. On a Vert.x {@link HttpServer}, as qits-workspace-daemon's {@code WorkspaceApi}
 * binds one — the server the estate's native daemons already compile.
 *
 * <p><b>Two parts, each switched on by itself</b> (qits-3004): git, below, and artifacts, {@code
 * /artifacts/…}, handed whole to {@link ArtifactsProxy}. A part that is off answers 404 under its
 * prefix; {@code /ready} is every part that is on. The images part (qits-3005) listens on a port of
 * its own ({@link ImageHttpServer}), but its readiness is answered here too ({@code /ready/images}),
 * so {@code /ready} stays every part on; with neither git nor artifacts on there is no listener here
 * and the image listener answers {@code /live} and {@code /ready…} through {@link #doors}.
 *
 * <p><b>Two git requests are answered, and nothing else is.</b>
 *
 * <ul>
 *   <li>{@code GET /git/<project>/<name>/info/refs?service=git-upload-pack}
 *   <li>{@code POST /git/<project>/<name>/git-upload-pack}
 * </ul>
 *
 * {@code <name>} with or without {@code .git} (a submodule's relative url resolves to the suffixed
 * form), {@code <project>} the project's id or its slug ({@link Catalog#byAddress}). Every other
 * request is 403 — {@code git-receive-pack} included, and checked before the repository, so a push
 * is refused the same way whether or not the mirror holds the repository: there is no write path.
 * The child is also run with {@code http.receivepack=false}, so even a request this class let through
 * by mistake could not push. A repository the mirror does not hold is 404, never proxied to githost:
 * a node whose workspaces should not use the mirror is the runner's to decide ({@code /ready}).
 *
 * <p><b>The CGI child gets an environment built from scratch</b> ({@link GitRunner#baseEnvironment}
 * plus the CGI variables), never the daemon's, which holds the client secret. {@code GIT_PROTOCOL}
 * is passed through from the {@code Git-Protocol} header, so a client that asks for protocol v2 gets
 * it; {@code uploadpack.allowFilter=true} lets it ask for a partial clone. {@code Content-Encoding:
 * gzip} request bodies (git sends large negotiations gzipped) are passed through as {@code
 * HTTP_CONTENT_ENCODING}, which {@code http-backend} inflates itself.
 *
 * <p><b>Both bodies stream.</b> The request body is queued as it arrives and written to the child's
 * stdin by a thread of its own, the request paused while the queue is long; the response is the
 * child's stdout after its CGI header block, written as it is read and waited on while Vert.x's write
 * queue is full. A pack of hundreds of megabytes never sits in memory, which the 512 MiB container
 * could not afford. At most {@link #MAX_EXCHANGES} children run at once; a request beyond that waits
 * for one to end.
 */
final class GitHttpServer {

  private static final Logger LOG = Logger.getLogger(GitHttpServer.class);

  /** How many {@code http-backend} children run at once. */
  static final int MAX_EXCHANGES = 8;

  /** {@code /git/<project>/<name>/<rest>}; the segments are checked again by {@link Repo#SEGMENT}. */
  private static final Pattern GIT_PATH = Pattern.compile("^/git/([^/]+)/([^/]+)/(.+)$");

  private static final String UPLOAD_PACK = "git-upload-pack";

  /** The request queue length past which the request is paused, and below which it resumes. */
  private static final int HIGH_WATER = 16;

  private static final int LOW_WATER = 4;

  private static final int CHUNK = 64 * 1024;

  private static final int MAX_CGI_HEADER = 64 * 1024;

  /** Answers the mirror directory relative to the data directory, when it is served. */
  @FunctionalInterface
  interface Resolver {
    Optional<String> servable(String project, String name);
  }

  /** One part's readiness, for {@code /ready} and {@code /ready/<part>}. */
  record Readiness(BooleanSupplier ready, Supplier<String> notReadyBecause) {}

  private final Vertx vertx;
  private final Path dataDir;
  private final Resolver resolver;
  private final Readiness gitReadiness;
  private final ArtifactsProxy artifacts;
  private final Readiness imagesReadiness;
  private final GitRunner git;
  private final Semaphore exchanges = new Semaphore(MAX_EXCHANGES);
  private final ExecutorService workers =
      Executors.newCachedThreadPool(
          r -> Thread.ofPlatform().daemon().name("qits-mirror-node-http-backend").unstarted(r));

  private HttpServer server;

  GitHttpServer(
      Vertx vertx,
      Path dataDir,
      Resolver resolver,
      BooleanSupplier ready,
      Supplier<String> notReadyBecause,
      GitRunner git) {
    this(vertx, dataDir, resolver, new Readiness(ready, notReadyBecause), null, null, git);
  }

  /** Git and artifacts, the images part off. */
  GitHttpServer(
      Vertx vertx,
      Path dataDir,
      Resolver resolver,
      Readiness gitReadiness,
      ArtifactsProxy artifacts,
      GitRunner git) {
    this(vertx, dataDir, resolver, gitReadiness, artifacts, null, git);
  }

  /**
   * @param resolver null when the git part is off: {@code /git/} is then 404
   * @param gitReadiness null when the git part is off
   * @param artifacts null when the artifacts part is off: {@code /artifacts/} is then 404
   * @param imagesReadiness null when the images part is off
   */
  GitHttpServer(
      Vertx vertx,
      Path dataDir,
      Resolver resolver,
      Readiness gitReadiness,
      ArtifactsProxy artifacts,
      Readiness imagesReadiness,
      GitRunner git) {
    this.vertx = vertx;
    this.dataDir = dataDir;
    this.resolver = resolver;
    this.gitReadiness = gitReadiness;
    this.artifacts = artifacts;
    this.imagesReadiness = imagesReadiness;
    this.git = git;
  }

  Future<HttpServer> listen(int port, String host) {
    server = vertx.createHttpServer();
    return server.requestHandler(this::onRequest).listen(port, host);
  }

  Future<Void> close() {
    workers.shutdownNow();
    return server == null ? Future.succeededFuture() : server.close();
  }

  private void onRequest(HttpServerRequest request) {
    String path = request.path();
    Readiness artifactsReadiness =
        artifacts == null ? null : new Readiness(artifacts::ready, artifacts::notReadyBecause);
    if (doors(request, gitReadiness, artifactsReadiness, imagesReadiness)) {
      return;
    }
    if (path != null
        && (path.equals("/artifacts")
            || path.startsWith("/artifacts/")
            || path.startsWith(ArtifactsProxy.HOSTED_NPM))) {
      if (artifacts == null) {
        plain(request, 404, "the artifacts part of this mirror is off\n");
      } else {
        artifacts.handle(request);
      }
      return;
    }
    if (resolver == null && path != null && path.startsWith("/git/")) {
      plain(request, 404, "the git part of this mirror is off\n");
      return;
    }
    Matcher git = path == null ? null : GIT_PATH.matcher(path);
    if (git == null || !git.matches()) {
      plain(
          request,
          403,
          "this mirror serves /git/, /artifacts/, /npm/npmjs/, /ready and /live, and nothing else\n");
      return;
    }
    String rest = git.group(3);
    boolean advertisement =
        request.method() == HttpMethod.GET
            && "info/refs".equals(rest)
            && UPLOAD_PACK.equals(request.getParam("service"));
    boolean uploadPack = request.method() == HttpMethod.POST && UPLOAD_PACK.equals(rest);
    if (!advertisement && !uploadPack) {
      plain(request, 403, "this mirror is read-only: only git-upload-pack is served\n");
      return;
    }
    String project = git.group(1);
    String name = git.group(2);
    String bare = name.endsWith(".git") ? name.substring(0, name.length() - 4) : name;
    if (!Repo.segment(project) || !Repo.segment(bare)) {
      plain(request, 404, "no such repository\n");
      return;
    }
    Optional<String> mirror = resolver.servable(project, bare);
    if (mirror.isEmpty()) {
      plain(request, 404, "this mirror does not hold " + project + "/" + bare + "\n");
      return;
    }
    new Exchange(request, mirror.get() + "/" + rest).start();
  }

  /**
   * {@code /live} and the readiness doors, answered when {@code request} is one of them; false
   * otherwise. Static so the image listener answers them the same way when it is the only listener.
   *
   * <p>{@code /live} is the image's HEALTHCHECK ({@link Probe}): the server answers, whatever any
   * part's readiness. {@code /ready}: every part that is on is ready — with only git on, exactly
   * what it meant before qits-3004. {@code /ready/git}, {@code /ready/artifacts} and {@code
   * /ready/images}: that part alone, 503 while it is off. Each argument is null when its part is
   * off.
   */
  static boolean doors(
      HttpServerRequest request, Readiness git, Readiness artifacts, Readiness images) {
    String path = request.path();
    if ("/live".equals(path)) {
      if (request.method() != HttpMethod.GET && request.method() != HttpMethod.HEAD) {
        plain(request, 405, "GET /live\n");
      } else {
        plain(request, 200, "live\n");
      }
      return true;
    }
    if (path == null || !(path.equals("/ready") || path.startsWith("/ready/"))) {
      return false;
    }
    if (request.method() != HttpMethod.GET && request.method() != HttpMethod.HEAD) {
      plain(request, 405, "GET " + path + "\n");
      return true;
    }
    switch (path) {
      case "/ready" -> {
        // The part is named only when more than one is on: git alone answers as it always did.
        int on = (git != null ? 1 : 0) + (artifacts != null ? 1 : 0) + (images != null ? 1 : 0);
        boolean several = on > 1;
        List<String> reasons = new ArrayList<>();
        reason(reasons, several ? "git: " : "", git);
        reason(reasons, several ? "artifacts: " : "", artifacts);
        reason(reasons, several ? "images: " : "", images);
        if (reasons.isEmpty()) {
          plain(request, 200, "ready\n");
        } else {
          plain(request, 503, "not ready: " + String.join("; ", reasons) + "\n");
        }
      }
      case "/ready/git" -> part(request, "git", git);
      case "/ready/artifacts" -> part(request, "artifacts", artifacts);
      case "/ready/images" -> part(request, "images", images);
      default -> plain(request, 404, "/ready, /ready/git, /ready/artifacts or /ready/images\n");
    }
    return true;
  }

  private static void reason(List<String> reasons, String label, Readiness readiness) {
    if (readiness != null && !readiness.ready().getAsBoolean()) {
      reasons.add(label + readiness.notReadyBecause().get());
    }
  }

  private static void part(HttpServerRequest request, String name, Readiness readiness) {
    if (readiness == null) {
      plain(request, 503, "the " + name + " part of this mirror is off\n");
    } else if (readiness.ready().getAsBoolean()) {
      plain(request, 200, "ready\n");
    } else {
      plain(request, 503, "not ready: " + readiness.notReadyBecause().get() + "\n");
    }
  }

  private static void plain(HttpServerRequest request, int status, String body) {
    request
        .response()
        .setStatusCode(status)
        .putHeader("Content-Type", "text/plain; charset=utf-8")
        .end(request.method() == HttpMethod.HEAD ? "" : body);
  }

  /** One request handed to one {@code git http-backend} child. */
  private final class Exchange {
    /**
     * The end-of-body sentinel, compared by identity. Per exchange, never static: a static Vert.x
     * buffer is folded into the native image heap, and its class is initialized at run time.
     */
    private final Buffer end = Buffer.buffer();

    private final HttpServerRequest request;
    private final HttpServerResponse response;
    private final String pathInfo;
    private final Context context;
    private final BlockingQueue<Buffer> inbox = new LinkedBlockingQueue<>();
    private final AtomicBoolean paused = new AtomicBoolean();
    private final AtomicBoolean clientGone = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<Void>> draining = new AtomicReference<>();
    private volatile Process process;

    Exchange(HttpServerRequest request, String pathInfo) {
      this.request = request;
      this.response = request.response();
      this.pathInfo = "/" + pathInfo;
      this.context = vertx.getOrCreateContext();
    }

    /** On the event loop: the body is queued from here on, the child is started on a worker. */
    void start() {
      request.handler(
          chunk -> {
            inbox.add(chunk);
            if (inbox.size() > HIGH_WATER && paused.compareAndSet(false, true)) {
              request.pause();
            }
          });
      request.endHandler(v -> inbox.add(end));
      request.exceptionHandler(
          e -> {
            clientGone.set(true);
            inbox.add(end);
          });
      response.closeHandler(v -> gone());
      response.exceptionHandler(e -> gone());
      workers.execute(this::run);
    }

    private void gone() {
      clientGone.set(true);
      inbox.add(end);
      CompletableFuture<Void> waiting = draining.get();
      if (waiting != null) {
        waiting.completeExceptionally(new IOException("the client went away"));
      }
      Process child = process;
      if (child != null) {
        child.destroyForcibly();
      }
    }

    private void run() {
      long started = System.nanoTime();
      try {
        exchanges.acquire();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        onContext(() -> respondIfOpen(503, "the mirror is stopping\n"));
        return;
      }
      try {
        exchange();
      } finally {
        exchanges.release();
        long millis = (System.nanoTime() - started) / 1_000_000;
        if (request.method() == HttpMethod.POST) {
          LOG.infof("served %s in %d ms", pathInfo, millis);
        } else {
          LOG.debugf("served %s %s in %d ms", request.method(), pathInfo, millis);
        }
      }
    }

    private void exchange() {
      ProcessBuilder builder =
          new ProcessBuilder(
              git.binary(),
              "-c",
              "http.receivepack=false",
              "-c",
              "uploadpack.allowFilter=true",
              "http-backend");
      Map<String, String> env = builder.environment();
      env.clear();
      env.putAll(git.baseEnvironment());
      env.putAll(cgiEnvironment());
      Process child;
      try {
        child = builder.start();
      } catch (IOException e) {
        LOG.errorf("cannot start git http-backend: %s", e.getMessage());
        onContext(() -> respondIfOpen(500, "the mirror could not run git\n"));
        drainInbox();
        return;
      }
      process = child;
      if (clientGone.get()) {
        child.destroyForcibly();
      }
      Thread stdin =
          Thread.ofPlatform()
              .daemon()
              .name("qits-mirror-node-http-backend-in")
              .start(() -> feed(child.getOutputStream()));
      Thread stderr =
          Thread.ofPlatform()
              .daemon()
              .name("qits-mirror-node-http-backend-err")
              .start(() -> logErrors(child.getErrorStream()));
      try (InputStream out = child.getInputStream()) {
        relay(out);
      } catch (IOException | RuntimeException e) {
        if (!clientGone.get()) {
          LOG.warnf("%s %s ended early: %s", request.method(), pathInfo, e.getMessage());
        }
        child.destroyForcibly();
        onContext(this::resetIfOpen);
      } finally {
        try {
          if (!child.waitFor(30, TimeUnit.SECONDS)) {
            child.destroyForcibly();
          }
          stdin.join(5000);
          stderr.join(5000);
        } catch (InterruptedException interrupted) {
          child.destroyForcibly();
          Thread.currentThread().interrupt();
        }
      }
    }

    /** RFC 3875's variables plus git's own, for this request only. */
    private Map<String, String> cgiEnvironment() {
      Map<String, String> cgi = new java.util.HashMap<>();
      cgi.put("GIT_PROJECT_ROOT", dataDir.toAbsolutePath().toString());
      cgi.put("GIT_HTTP_EXPORT_ALL", "1");
      cgi.put("PATH_INFO", pathInfo);
      cgi.put("REQUEST_METHOD", request.method().name());
      cgi.put("QUERY_STRING", request.query() == null ? "" : request.query());
      cgi.put("GATEWAY_INTERFACE", "CGI/1.1");
      cgi.put("SERVER_PROTOCOL", "HTTP/1.1");
      if (request.remoteAddress() != null && request.remoteAddress().host() != null) {
        cgi.put("REMOTE_ADDR", request.remoteAddress().host());
      }
      putHeader(cgi, "CONTENT_TYPE", "Content-Type");
      // Only when the client said it: absent, http-backend reads the (chunked) body to its end.
      putHeader(cgi, "CONTENT_LENGTH", "Content-Length");
      putHeader(cgi, "HTTP_CONTENT_ENCODING", "Content-Encoding");
      putHeader(cgi, "GIT_PROTOCOL", "Git-Protocol");
      return cgi;
    }

    private void putHeader(Map<String, String> cgi, String variable, String header) {
      String value = request.getHeader(header);
      if (value != null && !value.isBlank()) {
        cgi.put(variable, value);
      }
    }

    /** The request body, to the child's stdin, as it arrives. */
    private void feed(OutputStream stdin) {
      try (stdin) {
        while (true) {
          Buffer chunk = inbox.take();
          if (chunk == end) {
            return;
          }
          if (inbox.size() < LOW_WATER && paused.compareAndSet(true, false)) {
            onContext(request::resume);
          }
          stdin.write(chunk.getBytes());
        }
      } catch (IOException childClosedItsInput) {
        // http-backend stops reading on an error it has already answered; the rest is not needed.
        drainInbox();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    /** Lets a paused request run to its end when nobody reads it any more. */
    private void drainInbox() {
      inbox.clear();
      if (paused.compareAndSet(true, false)) {
        onContext(request::resume);
      }
    }

    /** The child's CGI header block onto the response, then every byte after it. */
    private void relay(InputStream out) throws IOException {
      CgiHead head = CgiHead.read(out);
      if (head == null) {
        throw new IOException("git http-backend wrote no CGI header block");
      }
      onContextAndWait(
          () -> {
            if (clientGone.get()) {
              return;
            }
            response.setStatusCode(head.status());
            if (head.statusMessage() != null) {
              response.setStatusMessage(head.statusMessage());
            }
            boolean length = false;
            for (String[] header : head.headers()) {
              response.putHeader(header[0], header[1]);
              length |= "Content-Length".equalsIgnoreCase(header[0]);
            }
            if (!length) {
              response.setChunked(true);
            }
          });
      if (head.rest().length > 0) {
        write(Buffer.buffer(head.rest()));
      }
      byte[] buffer = new byte[CHUNK];
      int read;
      while ((read = out.read(buffer)) >= 0) {
        if (read > 0) {
          write(Buffer.buffer(java.util.Arrays.copyOf(buffer, read)));
        }
      }
      onContextAndWait(
          () -> {
            if (!clientGone.get()) {
              response.end();
            }
          });
    }

    /** One chunk out; returns once Vert.x's write queue has room again. */
    private void write(Buffer chunk) throws IOException {
      CompletableFuture<Void> room = new CompletableFuture<>();
      draining.set(room);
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

    /** Runs {@code action} on the request's context and waits for it. */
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
        // A client that stops reading entirely is bounded here rather than holding a child forever.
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

    private void respondIfOpen(int status, String body) {
      if (!clientGone.get() && !response.headWritten()) {
        response
            .setStatusCode(status)
            .putHeader("Content-Type", "text/plain; charset=utf-8")
            .end(body);
      }
    }

    /** A response cut off mid-body cannot be finished honestly; the connection is closed instead. */
    private void resetIfOpen() {
      if (clientGone.get()) {
        return;
      }
      if (!response.headWritten()) {
        respondIfOpen(500, "git http-backend failed\n");
      } else {
        response.reset();
      }
    }

    private void logErrors(InputStream err) {
      try (err) {
        String text = new String(err.readNBytes(8192), StandardCharsets.UTF_8).strip();
        err.transferTo(OutputStream.nullOutputStream());
        if (!text.isEmpty()) {
          LOG.warnf("git http-backend %s: %s", pathInfo, text.replace('\n', ' '));
        }
      } catch (IOException ignored) {
        // The child is gone.
      }
    }
  }

  /**
   * A CGI response's header block: {@code Status:} read into the status, every other line kept as a
   * header, and the bytes read past the blank line kept for the body.
   */
  record CgiHead(int status, String statusMessage, List<String[]> headers, byte[] rest) {

    static CgiHead read(InputStream in) throws IOException {
      ByteArrayOutputStream seen = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int end = -1;
      int separator = 0;
      while (end < 0) {
        int read = in.read(buffer);
        if (read < 0) {
          return null;
        }
        seen.write(buffer, 0, read);
        if (seen.size() > MAX_CGI_HEADER) {
          throw new IOException("git http-backend's header block is over " + MAX_CGI_HEADER);
        }
        byte[] bytes = seen.toByteArray();
        for (int i = 0; i < bytes.length && end < 0; i++) {
          if (bytes[i] == '\n') {
            if (i + 1 < bytes.length && bytes[i + 1] == '\n') {
              end = i;
              separator = 2;
            } else if (i + 2 < bytes.length && bytes[i + 1] == '\r' && bytes[i + 2] == '\n') {
              end = i;
              separator = 3;
            }
          }
        }
      }
      byte[] bytes = seen.toByteArray();
      String block = new String(bytes, 0, end, StandardCharsets.ISO_8859_1);
      byte[] rest = java.util.Arrays.copyOfRange(bytes, end + separator, bytes.length);
      int status = 200;
      String message = null;
      List<String[]> headers = new ArrayList<>();
      for (String raw : block.split("\n")) {
        String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
        int colon = line.indexOf(':');
        if (colon <= 0) {
          continue;
        }
        String name = line.substring(0, colon).trim();
        String value = line.substring(colon + 1).trim();
        if ("Status".equalsIgnoreCase(name)) {
          String[] parts = value.split(" ", 2);
          try {
            status = Integer.parseInt(parts[0]);
          } catch (NumberFormatException notAStatus) {
            throw new IOException("git http-backend wrote a Status that is not one: " + value);
          }
          message = parts.length > 1 ? parts[1] : null;
        } else {
          headers.add(new String[] {name, value});
        }
      }
      return new CgiHead(status, message, headers, rest);
    }
  }
}
