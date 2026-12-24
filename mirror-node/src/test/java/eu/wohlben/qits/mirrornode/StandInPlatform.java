package eu.wohlben.qits.mirrornode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Everything the mirror dials, on one loopback port: qits-idp's token endpoint, qits-projects'
 * project listing, the githost's repository listing (qits-3387), qits-events' stream and a githost
 * that is a directory of bare repositories served by the real {@code git http-backend}. Every door but the token endpoint refuses a request
 * without the minted bearer, so a green test proves the bearer reached each of them — githost's
 * through git's environment-scoped {@code extraHeader}.
 */
final class StandInPlatform implements AutoCloseable {

  static final String TOKEN = "minted-token-1";

  final String projectId;
  final String projectSlug;
  final Path upstreamRoot;
  private final HttpServer server;

  /** The repositories the listing names, by repoId to name. Mutable: a test adds one later. */
  final Map<String, String> repositories = new java.util.concurrent.ConcurrentHashMap<>();

  /** The stream answers 503 until this is set. */
  volatile boolean streamOpen;

  /** Bumped to end every open stream, as an edge redeploy does. */
  volatile int streamGeneration;

  /** Frames the stream sends, in order. */
  final BlockingQueue<String> frames = new LinkedBlockingQueue<>();

  /** Every token request's form body. */
  final List<String> tokenRequests = new CopyOnWriteArrayList<>();

  /** Every githost request's path and Authorization header. */
  final List<String> githostRequests = new CopyOnWriteArrayList<>();

  StandInPlatform(String projectId, String projectSlug, Path upstreamRoot) throws IOException {
    this.projectId = projectId;
    this.projectSlug = projectSlug;
    this.upstreamRoot = upstreamRoot;
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext("/idp/token", this::token);
    server.createContext("/projects/api/projects", this::projects);
    server.createContext("/githost/api/projects/", this::repositories);
    server.createContext("/events/api/stream", this::stream);
    server.createContext("/git/", this::githost);
    server.start();
  }

  String origin() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void token(HttpExchange exchange) throws IOException {
    tokenRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    respond(
        exchange,
        200,
        new JsonObject().put("access_token", TOKEN).put("expires_in", 3600).encode());
  }

  private boolean authorized(HttpExchange exchange) throws IOException {
    if (("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
      return true;
    }
    respond(exchange, 401, "{}");
    return false;
  }

  private void projects(HttpExchange exchange) throws IOException {
    if (!authorized(exchange)) {
      return;
    }
    String path = exchange.getRequestURI().getPath();
    if (path.equals("/projects/api/projects")) {
      JsonObject project = new JsonObject().put("id", projectId).put("slug", projectSlug);
      respond(
          exchange,
          200,
          new JsonObject()
              .put("entries", new JsonArray().add(new JsonObject().put("project", project)))
              .encode());
      return;
    }
    respond(exchange, 404, "{}");
  }

  /** The githost's repository listing of the one project, as {@code entries[].repository}. */
  private void repositories(HttpExchange exchange) throws IOException {
    if (!authorized(exchange)) {
      return;
    }
    String path = exchange.getRequestURI().getPath();
    if (path.equals("/githost/api/projects/" + projectSlug + "/repositories")
        || path.equals("/githost/api/projects/" + projectId + "/repositories")) {
      JsonArray entries = new JsonArray();
      repositories.forEach(
          (id, name) ->
              entries.add(
                  new JsonObject()
                      .put("declared", true)
                      .put(
                          "repository",
                          new JsonObject()
                              .put("id", id)
                              .put("name", name)
                              .put("projectSlug", projectSlug))));
      respond(exchange, 200, new JsonObject().put("entries", entries).encode());
      return;
    }
    respond(exchange, 404, "{}");
  }

  private void stream(HttpExchange exchange) throws IOException {
    if (!authorized(exchange)) {
      return;
    }
    if (!streamOpen) {
      respond(exchange, 503, "not yet");
      return;
    }
    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, 0);
    int generation = streamGeneration;
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(":open\n\n".getBytes(StandardCharsets.UTF_8));
      out.flush();
      while (generation == streamGeneration) {
        String frame;
        try {
          frame = frames.poll(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          return;
        }
        String chunk = frame == null ? ":keepalive\n\n" : "data:" + frame + "\n\n";
        out.write(chunk.getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
    } catch (IOException clientGone) {
      // The mirror closed the stream.
    }
  }

  /** githost: {@code /git/<project>/<name>} through {@code git http-backend} over the bare repos. */
  private void githost(HttpExchange exchange) throws IOException {
    githostRequests.add(
        exchange.getRequestURI().getPath()
            + " "
            + exchange.getRequestHeaders().getFirst("Authorization"));
    if (!authorized(exchange)) {
      return;
    }
    ProcessBuilder builder =
        new ProcessBuilder("git", "http-backend").redirectError(ProcessBuilder.Redirect.DISCARD);
    Map<String, String> env = builder.environment();
    env.clear();
    env.putAll(Gits.environment(upstreamRoot));
    env.put("GIT_PROJECT_ROOT", upstreamRoot.toString());
    env.put("GIT_HTTP_EXPORT_ALL", "1");
    env.put("PATH_INFO", exchange.getRequestURI().getPath().substring("/git".length()));
    env.put("REQUEST_METHOD", exchange.getRequestMethod());
    String query = exchange.getRequestURI().getRawQuery();
    env.put("QUERY_STRING", query == null ? "" : query);
    copy(exchange, env, "Content-Type", "CONTENT_TYPE");
    copy(exchange, env, "Content-Encoding", "HTTP_CONTENT_ENCODING");
    copy(exchange, env, "Git-Protocol", "GIT_PROTOCOL");
    Process child = builder.start();
    try (OutputStream stdin = child.getOutputStream();
        InputStream body = exchange.getRequestBody()) {
      body.transferTo(stdin);
    }
    try (InputStream stdout = child.getInputStream()) {
      GitHttpServer.CgiHead head = GitHttpServer.CgiHead.read(stdout);
      if (head == null) {
        respond(exchange, 500, "no CGI head");
        return;
      }
      for (String[] header : head.headers()) {
        exchange.getResponseHeaders().add(header[0], header[1]);
      }
      exchange.sendResponseHeaders(head.status(), 0);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(head.rest());
        stdout.transferTo(out);
      }
    }
  }

  private static void copy(HttpExchange exchange, Map<String, String> env, String header, String var) {
    String value = exchange.getRequestHeaders().getFirst(header);
    if (value != null) {
      env.put(var, value);
    }
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }
}
