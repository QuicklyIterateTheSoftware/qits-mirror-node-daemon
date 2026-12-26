package eu.wohlben.qits.mirrornode;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * Entry point, and <b>the one CDI shell</b>: it reads the environment ({@link MirrorNodeSettings}),
 * news up the plain classes that do the work and keeps the process alive until it is stopped. Every
 * class below it takes its collaborators as constructor arguments, which is what lets the suite run
 * the whole mirror against stand-ins with no container ({@code MirrorNodeIT}).
 *
 * <p><b>Two answers come before Quarkus starts</b>, as the runner's {@code health} does: {@code
 * --version} (the release's smoke probe: one line, the binary's name and version) and {@code probe}
 * (the image's {@code HEALTHCHECK}, {@link Probe}).
 *
 * <p>A healthy mirror never exits: a refused listing, a failed clone and a dropped stream are all
 * retried. Only an environment it cannot start with ends it, with {@link
 * MirrorNodeSettings#MISCONFIGURED} and one sentence, and a port it cannot bind, with {@code 1} — the
 * runner's {@code --restart unless-stopped} then starts it again.
 */
@QuarkusMain
public class Main {

  private static final Logger LOG = Logger.getLogger(Main.class);

  public static void main(String... args) {
    if (args.length == 1 && "--version".equals(args[0])) {
      System.out.println(MirrorNodeBinary.NAME + " " + MirrorNodeBinary.VERSION);
      return;
    }
    if (args.length >= 1 && "probe".equals(args[0])) {
      System.exit(Probe.run(System::getenv, System.out));
    }
    Quarkus.run(MirrorNodeApplication.class, args);
  }

  public static class MirrorNodeApplication implements QuarkusApplication {

    @Inject Vertx vertx;

    @Override
    public int run(String... args) throws Exception {
      return Main.run(vertx, System::getenv, true);
    }
  }

  /**
   * The mirror, until Quarkus is asked to exit ({@code waitForExit}) or, in the suite, never — the
   * suite builds the pieces itself and uses this only for the refusals.
   */
  static int run(Vertx vertx, Function<String, String> env, boolean waitForExit)
      throws InterruptedException {
    MirrorNodeSettings settings;
    try {
      settings = MirrorNodeSettings.parse(env);
    } catch (MirrorNodeSettings.Invalid invalid) {
      LOG.errorf("%s cannot start: %s. Exiting.", MirrorNodeBinary.NAME, invalid.getMessage());
      return MirrorNodeSettings.MISCONFIGURED;
    }
    if (settings.git()) {
      try {
        Files.createDirectories(settings.dataDir());
      } catch (IOException e) {
        LOG.errorf(
            "%s cannot start: the data directory %s cannot be created (%s). Exiting.",
            MirrorNodeBinary.NAME, settings.dataDir(), e.getMessage());
        return MirrorNodeSettings.MISCONFIGURED;
      }
    }
    ImageStore imageStore = null;
    if (settings.images()) {
      try {
        imageStore = ImageStore.open(settings.imagesDir(), settings.imagesMaxBytes());
      } catch (IOException e) {
        LOG.errorf(
            "%s cannot start: the images directory %s cannot be opened (%s). Exiting.",
            MirrorNodeBinary.NAME, settings.imagesDir(), e.getMessage());
        return MirrorNodeSettings.MISCONFIGURED;
      }
    }
    LOG.infof("%s %s starting: %s", MirrorNodeBinary.NAME, MirrorNodeBinary.VERSION, settings);

    HttpClient http = httpClient();
    Bearer bearer =
        new Bearer(
            http,
            settings.tokenUrl(),
            settings.clientId(),
            settings.clientSecret(),
            settings.audience(),
            System::currentTimeMillis);
    // Clones of githost's largest repositories over a slow node link run for many minutes; the
    // low-speed pair, not this, is what ends a stalled one (GitRunner).
    GitRunner git =
        new GitRunner(
            "git", GitRunner.daemonEnvironment(System.getenv()), Duration.ofMinutes(60));
    // With git off, none of the git half exists: no store, no listing, no stream.
    MirrorNode node = null;
    if (settings.git()) {
      MirrorStore store = new MirrorStore(settings.dataDir(), settings.githostUrl(), git, bearer);
      node =
          new MirrorNode(
              new ProjectsDirectory(
                      http, settings.projectsUrl(), settings.githostApiUrl(), bearer)
                  ::list,
              store,
              settings.syncParallelism(),
              MirrorNode.FIRST_RETRY,
              MirrorNode.MAX_RETRY,
              MirrorNode.LISTING_RETRY);
    }
    ArtifactsProxy artifacts = null;
    ArtifactStore artifactStore = null;
    if (settings.artifacts()) {
      artifactStore =
          new ArtifactStore(
              settings.artifactsDir(),
              settings.artifactsMirrorMaxBytes(),
              System::currentTimeMillis);
      artifacts =
          new ArtifactsProxy(
              vertx,
              artifactStore,
              settings.registryUrl(),
              settings.goModulePrefix(),
              ArtifactsProxy.client(),
              bearer,
              ArtifactsProxy.TIMEOUT);
      try {
        artifacts.start();
      } catch (IOException e) {
        LOG.errorf(
            "%s cannot start: the artifacts directory %s cannot be created (%s). Exiting.",
            MirrorNodeBinary.NAME, settings.artifactsDir(), e.getMessage());
        artifacts.stop();
        return MirrorNodeSettings.MISCONFIGURED;
      }
    }
    MirrorNode gitNode = node;
    // The images part (qits-3005) listens on a port of its own, buildkitd's; its readiness is one
    // more part of /ready, wherever /ready is served.
    ImageHttpServer[] images = new ImageHttpServer[1];
    GitHttpServer.Readiness imagesReadiness =
        settings.images()
            ? new GitHttpServer.Readiness(
                () -> images[0] != null && images[0].notReadyBecause() == null,
                () -> images[0] == null ? "not started" : images[0].notReadyBecause())
            : null;
    // The git listener exists while git or artifacts is on; with images alone, the image listener
    // answers /live and /ready… itself.
    boolean mainListener = settings.git() || settings.artifacts();
    GitHttpServer server = null;
    if (mainListener) {
      server =
          new GitHttpServer(
              vertx,
              settings.dataDir(),
              gitNode == null ? null : gitNode::servable,
              gitNode == null
                  ? null
                  : new GitHttpServer.Readiness(gitNode::ready, gitNode::notReadyBecause),
              artifacts,
              imagesReadiness,
              git);
      if (!listen(
          server.listen(settings.port(), settings.bindAddress()),
          settings.bindAddress(),
          settings.port())) {
        return 1;
      }
      LOG.infof(
          "serving%s%s on %s:%d; /ready answers 503 until every part that is on is ready",
          settings.git() ? " git-upload-pack" : "",
          settings.artifacts() ? " artifacts" : "",
          settings.bindAddress(),
          settings.port());
    }
    if (settings.images()) {
      images[0] =
          new ImageHttpServer(
              vertx,
              imageStore,
              new RegistryUpstream(
                  http,
                  settings.clientId(),
                  settings.clientSecret(),
                  System::currentTimeMillis,
                  Thread::sleep,
                  RegistryUpstream.RETRY_BUDGET),
              settings.registryUrl(),
              mainListener ? null : imagesReadiness);
      if (!listen(
          images[0].listen(settings.imagesPort(), settings.imagesBindAddress()),
          settings.imagesBindAddress(),
          settings.imagesPort())) {
        if (server != null) {
          server.close();
        }
        return 1;
      }
      LOG.infof(
          "serving the image cache on %s:%d in front of %s",
          settings.imagesBindAddress(),
          settings.imagesPort(),
          settings.registryUrl());
    }

    // The inventory sync (qits-3020): what the platform GC removed leaves the registry part and the
    // image cache, at start — a node that was offline catches up here — and on the interval.
    InventorySync inventory = null;
    if (settings.artifacts() || settings.images()) {
      inventory =
          new InventorySync(
              new Inventory(http, bearer, Inventory.TIMEOUT),
              artifactStore,
              settings.registryUrl(),
              imageStore,
              System::currentTimeMillis);
      inventory.start(settings.inventoryInterval());
    }

    EventFollower follower = null;
    Thread stream = null;
    if (gitNode != null) {
      gitNode.start();
      follower =
          new EventFollower(
              http,
              settings.eventsUrl(),
              bearer,
              gitNode,
              EventFollower.IDLE_LIMIT,
              EventFollower.FIRST_BACKOFF,
              EventFollower.MAX_BACKOFF);
      stream = Thread.ofPlatform().daemon().name("qits-mirror-node-stream").start(follower);
    }
    if (waitForExit) {
      Quarkus.waitForExit();
    }
    if (inventory != null) {
      inventory.stop();
    }
    if (follower != null) {
      follower.stop();
      stream.join(5000);
    }
    if (gitNode != null) {
      gitNode.stop();
    }
    if (artifacts != null) {
      artifacts.stop();
    }
    if (server != null) {
      server.close();
    }
    if (images[0] != null) {
      images[0].close();
    }
    return 0;
  }

  /** Waits for a listener to bind; false, logged, when it cannot — the process then exits 1. */
  private static boolean listen(Future<HttpServer> listening, String address, int port) {
    try {
      listening.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
      return true;
    } catch (Exception bindFailed) {
      LOG.errorf(
          "%s cannot listen on %s:%d (%s). Exiting.",
          MirrorNodeBinary.NAME, address, port, bindFailed.getMessage());
      return false;
    }
  }

  /**
   * The shared client for upstream requests. HTTP/1.1, not the JDK's default HTTP/2: HTTP/2 puts all
   * concurrent requests to a host on one connection, and a TCP connection through the gateway
   * carries only ~0.6 MB/s; HTTP/1.1 opens one connection per concurrent request (qits-5360).
   */
  static HttpClient httpClient() {
    return HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
  }
}
