package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import java.io.ByteArrayOutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole mirror against a stand-in platform ({@link StandInPlatform}): a githost that is real
 * {@code git http-backend} over bare repositories, the projects listing, the token endpoint and the
 * event stream. Real git on both sides; the pieces wired as {@link Main#run} wires them.
 */
@EnabledOnOs(OS.LINUX)
class MirrorNodeEndToEndTest {

  static final String PROJECT = "0b6cbfde-9945-4d78-b980-1dac2e1e1a7a";
  static final String SLUG = "demo";

  @TempDir Path temp;

  private Path home;
  private StandInPlatform platform;
  private Vertx vertx;
  private MirrorNode node;
  private GitHttpServer server;
  private EventFollower follower;
  private Thread stream;
  private int port;
  private final HttpClient http =
      HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

  @BeforeEach
  void setUp() throws Exception {
    home = Files.createDirectories(temp.resolve("home"));
    Path upstream = Files.createDirectories(temp.resolve("upstream").resolve(PROJECT));
    seed(upstream, "alpha");
    seed(upstream, "beta");
    platform = new StandInPlatform(PROJECT, SLUG, temp.resolve("upstream"));
    platform.repositories.put("repo-alpha", "alpha");
    platform.repositories.put("repo-beta", "beta");

    HttpClient platformHttp =
        HttpClient.newBuilder()
            .proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    Bearer bearer =
        new Bearer(
            platformHttp,
            URI.create(platform.origin() + "/idp/token"),
            "node-mirror-client",
            "s3cret",
            MirrorNodeSettings.DEFAULT_AUDIENCE,
            System::currentTimeMillis);
    Map<String, String> gitEnv = new java.util.HashMap<>(Gits.environment(home));
    gitEnv.putAll(GitRunner.fixed());
    GitRunner git = new GitRunner("git", gitEnv, Duration.ofMinutes(2));
    Path data = temp.resolve("data");
    MirrorStore store = new MirrorStore(data, platform.origin() + "/git", git, bearer);
    node =
        new MirrorNode(
            new ProjectsDirectory(platformHttp, platform.origin(), platform.origin(), bearer)::list,
            store,
            2,
            Duration.ofMillis(200),
            Duration.ofSeconds(1),
            Duration.ofMillis(200));
    vertx = Vertx.vertx();
    server = new GitHttpServer(vertx, data, node::servable, node::ready, node::notReadyBecause, git);
    port =
        server
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS)
            .actualPort();
    follower =
        new EventFollower(
            platformHttp,
            platform.origin(),
            bearer,
            node,
            Duration.ofSeconds(2),
            Duration.ofMillis(100),
            Duration.ofMillis(300));
  }

  @AfterEach
  void tearDown() throws Exception {
    if (follower != null) {
      follower.stop();
    }
    if (stream != null) {
      stream.join(5000);
    }
    node.stop();
    server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    platform.close();
  }

  @Test
  void theMirrorServesUploadPackFollowsPushesAndRefusesEverythingElse() throws Exception {
    // Nothing read yet: not ready — but live, which is all the image's healthcheck asks.
    assertEquals(503, get("/ready").statusCode());
    assertEquals(503, get("/ready/git").statusCode());
    assertEquals(200, get("/live").statusCode());
    assertEquals(Probe.LIVE, probe());

    node.start();
    stream = Thread.ofPlatform().daemon().start(follower);
    await(() -> node.notReadyBecause() != null && node.notReadyBecause().contains("stream"));
    // Every repository held, but the stream is refused: a mirror that may lag is still not ready.
    HttpResponse<String> synced = get("/ready");
    assertEquals(503, synced.statusCode());
    assertTrue(synced.body().contains("event stream"), synced.body());

    platform.streamOpen = true;
    await(() -> get("/ready").statusCode() == 200);
    assertEquals(200, get("/ready/git").statusCode());
    assertEquals(503, get("/ready/artifacts").statusCode(), "the artifacts part is off");
    assertEquals(503, get("/ready/images").statusCode(), "the images part is off");
    assertEquals(Probe.LIVE, probe());

    // A clone through the mirror, asking for protocol v2, by project id and with the .git suffix.
    Path work = temp.resolve("work");
    Gits.Run clone =
        Gits.git(
                home,
                null,
                Map.of("GIT_TRACE_PACKET", "1"),
                "-c",
                "protocol.version=2",
                "clone",
                mirrorUrl(PROJECT, "alpha.git"),
                work.toString())
            .ok();
    assertTrue(clone.stderr().contains("version 2"), "protocol v2 was spoken: " + clone.stderr());
    assertEquals(upstreamHead("alpha"), Gits.git(home, work, "rev-parse", "HEAD").ok().stdout().strip());
    // By slug and without the suffix, too.
    Gits.git(home, null, "ls-remote", mirrorUrl(SLUG, "beta")).ok();

    // A push to githost, then the event githost would publish for it — on the id-addressed URL,
    // so it carries no projectId or repoName.
    String before = upstreamHead("alpha");
    pushUpstream("alpha", "second commit");
    String after = upstreamHead("alpha");
    assertNotEquals(before, after);
    platform.frames.add(RepoResolutionTest.frame("SCMPublishCommit", "repo-alpha", null, null));
    await(
        () ->
            Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "alpha"), "refs/heads/main")
                .stdout()
                .startsWith(after));
    Gits.git(home, work, "fetch", "origin").ok();
    Gits.git(home, work, "cat-file", "-e", after + "^{commit}").ok();

    // No write path: receive-pack is 403 whatever its spelling, and a push fails.
    assertEquals(403, get("/git/" + PROJECT + "/alpha.git/info/refs?service=git-receive-pack").statusCode());
    assertEquals(403, post("/git/" + PROJECT + "/alpha.git/git-receive-pack", new byte[] {'0', '0', '0', '0'}, Map.of()).statusCode());
    assertEquals(403, get("/git/" + PROJECT + "/unknown/info/refs?service=git-receive-pack").statusCode());
    Gits.Run push = Gits.git(home, work, "push", "origin", "HEAD:refs/heads/from-mirror");
    assertNotEquals(0, push.exitCode(), "a push through the mirror must fail");
    assertTrue(
        Gits.git(home, null, "--git-dir", upstream("alpha").toString(), "branch", "--list", "from-mirror")
            .ok()
            .stdout()
            .isBlank());
    // Anything else is 403 as well; a repository the mirror does not hold is 404.
    assertEquals(403, get("/git/" + PROJECT + "/alpha.git/HEAD").statusCode());
    assertEquals(403, get("/git/" + PROJECT + "/alpha.git/info/refs").statusCode());
    assertEquals(403, get("/elsewhere").statusCode());
    assertEquals(404, get("/git/" + PROJECT + "/unknown/info/refs?service=git-upload-pack").statusCode());

    // A gzipped protocol v2 request body is inflated by http-backend, as git sends a large one.
    HttpResponse<String> lsRefs =
        post(
            "/git/" + PROJECT + "/alpha/git-upload-pack",
            gzip("0014command=ls-refs\n00010000"),
            Map.of(
                "Content-Type", "application/x-git-upload-pack-request",
                "Content-Encoding", "gzip",
                "Git-Protocol", "version=2"));
    assertEquals(200, lsRefs.statusCode());
    assertTrue(lsRefs.body().contains(after + " refs/heads/main"), lsRefs.body());

    // A repository created after the listing was read: its first event reads the listing again
    // and clones it.
    seed(temp.resolve("upstream").resolve(PROJECT), "gamma");
    platform.repositories.put("repo-gamma", "gamma");
    platform.frames.add(RepoResolutionTest.frame("SCMPublishCommit", "repo-gamma", PROJECT, "gamma"));
    await(() -> Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "gamma")).exitCode() == 0);

    // The bearer: minted with client_secret_post and the audience, and sent to githost.
    assertTrue(platform.tokenRequests.getFirst().contains("grant_type=client_credentials"));
    assertTrue(platform.tokenRequests.getFirst().contains("client_secret=s3cret"));
    assertTrue(platform.tokenRequests.getFirst().contains("audience=qits-platform"));
    assertTrue(
        platform.githostRequests.stream()
            .allMatch(line -> line.endsWith("Bearer " + StandInPlatform.TOKEN)),
        platform.githostRequests.toString());
    // ... and never written into a mirror's config.
    String config =
        Files.readString(temp.resolve("data").resolve(PROJECT).resolve("alpha.git").resolve("config"));
    assertTrue(!config.contains(StandInPlatform.TOKEN) && !config.contains("extraHeader"), config);
  }

  @Test
  void aStreamReconnectFetchesEveryRepositoryAgain() throws Exception {
    platform.streamOpen = true;
    node.start();
    stream = Thread.ofPlatform().daemon().start(follower);
    await(node::ready);

    // A push nobody announces — as though it happened while the stream was down.
    pushUpstream("beta", "pushed during an outage");
    String after = upstreamHead("beta");
    // The stream ends (an edge redeploy) and the same follower connects again by itself.
    platform.streamGeneration++;
    await(
        () ->
            Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "beta"), "refs/heads/main")
                .stdout()
                .startsWith(after));
    await(node::ready);
  }

  @Test
  void anArchiveIsServedUnderItsNewNameWithoutAReconnect() throws Exception {
    platform.streamOpen = true;
    node.start();
    stream = Thread.ofPlatform().daemon().start(follower);
    await(node::ready);
    Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "alpha")).ok();

    // githost archives alpha: the same repository id under a new name, its bare directory moved.
    Files.move(upstream("alpha"), upstream("archived_alpha"));
    platform.repositories.put("repo-alpha", "archived_alpha");
    platform.frames.add(
        RepoResolutionTest.lifecycleFrame("RepositoryArchived", "repo-alpha", SLUG, "archived_alpha"));

    await(() -> Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "archived_alpha")).exitCode() == 0);
    await(() -> get("/git/" + PROJECT + "/alpha/info/refs?service=git-upload-pack").statusCode() == 404);
    assertEquals(upstreamHeadAt("archived_alpha"),
        Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "archived_alpha"), "refs/heads/main")
            .ok().stdout().split("\\s")[0]);
    // Beta is untouched, and the stream was never reconnected.
    Gits.git(home, null, "ls-remote", mirrorUrl(PROJECT, "beta")).ok();
    assertEquals(0, platform.streamGeneration);
  }

  // --- helpers ------------------------------------------------------------------------------------

  /** {@code qits-mirror-node probe}, as the HEALTHCHECK runs it, against this server. */
  private int probe() {
    Map<String, String> env =
        Map.of(
            MirrorNodeSettings.BIND_ADDRESS, "127.0.0.1",
            MirrorNodeSettings.PORT, String.valueOf(port));
    return Probe.run(env::get, new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
  }

  private String mirrorUrl(String project, String name) {
    return "http://127.0.0.1:" + port + "/git/" + project + "/" + name;
  }

  private Path upstream(String name) {
    return temp.resolve("upstream").resolve(PROJECT).resolve(name + ".git");
  }

  private String upstreamHead(String name) throws Exception {
    return Gits.git(home, null, "--git-dir", upstream(name).toString(), "rev-parse", "refs/heads/main")
        .ok()
        .stdout()
        .strip();
  }

  private String upstreamHeadAt(String name) throws Exception {
    return upstreamHead(name);
  }

  /** A bare repository with one commit on main, made through a scratch clone. */
  private void seed(Path projectDir, String name) throws Exception {
    Path bare = projectDir.resolve(name + ".git");
    Gits.git(home, null, "init", "--quiet", "--bare", "--initial-branch=main", bare.toString()).ok();
    Path scratch = temp.resolve("seed-" + name);
    Gits.git(home, null, "clone", "--quiet", bare.toString(), scratch.toString()).ok();
    Files.writeString(scratch.resolve("README.md"), name + "\n");
    Gits.git(home, scratch, "add", "README.md").ok();
    Gits.git(home, scratch, "commit", "--quiet", "-m", "first commit").ok();
    Gits.git(home, scratch, "push", "--quiet", "origin", "HEAD:refs/heads/main").ok();
  }

  private void pushUpstream(String name, String message) throws Exception {
    Path scratch = temp.resolve("seed-" + name);
    Gits.git(home, scratch, "pull", "--quiet", "--ff-only", "origin", "main").ok();
    Files.writeString(scratch.resolve("README.md"), message + "\n", java.nio.file.StandardOpenOption.APPEND);
    Gits.git(home, scratch, "commit", "--quiet", "-am", message).ok();
    Gits.git(home, scratch, "push", "--quiet", "origin", "HEAD:refs/heads/main").ok();
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
  }

  private HttpResponse<String> post(String path, byte[] body, Map<String, String> headers)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    headers.forEach(request::header);
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
  }

  private static byte[] gzip(String text) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
      gz.write(text.getBytes(StandardCharsets.US_ASCII));
    }
    return bytes.toByteArray();
  }

  /** The suite's one wait: a condition polled for up to 30 s. */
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
}
