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
 * <p>A healthy mirror never exits: a refused listing, a failed clone, a dropped stream and a failed
 * image fill are all retried or answered. Only an environment it cannot start with ends it, with
 * {@link MirrorNodeSettings#MISCONFIGURED} and one sentence, and a port it cannot bind (either
 * kind's), with {@code 1} — the runner's {@code --restart unless-stopped} then starts it again.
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
   *
   * <p>Each kind starts only while it is on (qits-3005): with git off there is no git listener, no
   * listing, no sync and no event stream, and the readiness doors move to the image listener.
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
    ImageStore images = null;
    if (settings.images()) {
      try {
        images = ImageStore.open(settings.imagesDir(), settings.imagesMaxBytes());
      } catch (IOException e) {
        LOG.errorf(
            "%s cannot start: the image cache %s cannot be opened (%s). Exiting.",
            MirrorNodeBinary.NAME, settings.imagesDir(), e.getMessage());
        return MirrorNodeSettings.MISCONFIGURED;
      }
    }
    LOG.infof("%s %s starting: %s", MirrorNodeBinary.NAME, MirrorNodeBinary.VERSION, settings);

    HttpClient http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    MirrorNode node = null;
    GitRunner git = null;
    Bearer bearer = null;
    if (settings.git()) {
      bearer =
          new Bearer(
              http,
              settings.tokenUrl(),
              settings.clientId(),
              settings.clientSecret(),
              settings.audience(),
              System::currentTimeMillis);
      // Clones of githost's largest repositories over a slow node link run for many minutes; the
      // low-speed pair, not this, is what ends a stalled one (GitRunner).
      git =
          new GitRunner(
              "git", GitRunner.daemonEnvironment(System.getenv()), Duration.ofMinutes(60));
      MirrorStore store = new MirrorStore(settings.dataDir(), settings.githostUrl(), git, bearer);
      node =
          new MirrorNode(
              new ProjectsDirectory(http, settings.projectsUrl(), bearer)::list,
              store,
              settings.syncParallelism(),
              MirrorNode.FIRST_RETRY,
              MirrorNode.MAX_RETRY,
              MirrorNode.LISTING_RETRY);
    }
    MirrorNode gitNode = node;
    ImageHttpServer[] imageServer = new ImageHttpServer[1];
    Readiness readiness =
        new Readiness(
            settings.git(),
            gitNode == null
                ? () -> "off"
                : Readiness.fromPair(gitNode::ready, gitNode::notReadyBecause),
            settings.images(),
            () -> imageServer[0] == null ? "not started" : imageServer[0].notReadyBecause());

    GitHttpServer gitServer = null;
    if (settings.git()) {
      gitServer = new GitHttpServer(vertx, settings.dataDir(), node::servable, readiness, git);
      if (!listen(
          gitServer.listen(settings.port(), settings.bindAddress()),
          settings.bindAddress(),
          settings.port())) {
        return 1;
      }
      LOG.infof(
          "serving git-upload-pack on %s:%d; /ready/git answers 503 until synced",
          settings.bindAddress(), settings.port());
    }
    if (settings.images()) {
      imageServer[0] =
          new ImageHttpServer(
              vertx,
              images,
              new RegistryUpstream(
                  http, settings.clientId(), settings.clientSecret(), System::currentTimeMillis),
              settings.registryUrl(),
              settings.imageMirrorUrl(),
              settings.git() ? null : readiness);
      if (!listen(
          imageServer[0].listen(settings.imagesPort(), settings.imagesBindAddress()),
          settings.imagesBindAddress(),
          settings.imagesPort())) {
        if (gitServer != null) {
          gitServer.close();
        }
        return 1;
      }
      LOG.infof(
          "serving the image cache on %s:%d in front of %s and %s",
          settings.imagesBindAddress(),
          settings.imagesPort(),
          settings.registryUrl(),
          settings.imageMirrorUrl());
    }

    EventFollower follower = null;
    Thread stream = null;
    if (settings.git()) {
      node.start();
      follower =
          new EventFollower(
              http,
              settings.eventsUrl(),
              bearer,
              node,
              EventFollower.IDLE_LIMIT,
              EventFollower.FIRST_BACKOFF,
              EventFollower.MAX_BACKOFF);
      stream = Thread.ofPlatform().daemon().name("qits-mirror-node-stream").start(follower);
    }
    if (waitForExit) {
      Quarkus.waitForExit();
    }
    if (follower != null) {
      follower.stop();
      stream.join(5000);
    }
    if (node != null) {
      node.stop();
    }
    if (gitServer != null) {
      gitServer.close();
    }
    if (imageServer[0] != null) {
      imageServer[0].close();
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
}
