package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.function.Function;

/**
 * {@code qits-mirror-node probe}: the image's {@code HEALTHCHECK}. Asks this container's own server
 * for {@code /live} on {@code $QITS_MIRROR_NODE_BIND_ADDRESS:$QITS_MIRROR_NODE_PORT} (the loopback
 * when the bind address is {@code 0.0.0.0}; the container shares the host's network, so the bind
 * address is where the server is) and exits {@code 0} on a 200, {@code
 * 1} on anything else — Docker's healthy and unhealthy.
 *
 * <p><b>Liveness, not readiness</b> (qits-3004): with two parts that are ready independently, a
 * health that meant {@code /ready} would couple them — a git mirror still cloning the estate would
 * mark the container unhealthy while its artifacts cache could serve. So the health says only that
 * the server answers, and the system runner probes {@code /ready/git}, {@code /ready/artifacts} and
 * {@code /ready/images} itself before it routes each part. With git and artifacts both off there is
 * no git listener, and {@code /live} is asked of the image listener ({@code
 * $QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS:$QITS_MIRROR_NODE_IMAGES_PORT}) instead. The binary's own probe rather than {@code curl}, so the image needs no
 * HTTP client beside the daemon.
 *
 * <p>Answered before Quarkus starts ({@link Main#main}): a probe every few seconds must not boot an
 * application, and must not need the credentials the daemon itself needs.
 */
final class Probe {

  static final int LIVE = 0;
  static final int NOT_LIVE = 1;

  private Probe() {}

  static int run(Function<String, String> env, PrintStream out) {
    int port;
    String host;
    try {
      if (MirrorNodeSettings.git(env) || MirrorNodeSettings.artifacts(env)) {
        port = MirrorNodeSettings.port(env);
        host = MirrorNodeSettings.probeHost(MirrorNodeSettings.bindAddress(env));
      } else {
        // Images alone (qits-3005): the image listener is the only one, and answers /live itself.
        port = MirrorNodeSettings.imagesPort(env);
        host = MirrorNodeSettings.probeHost(MirrorNodeSettings.imagesBindAddress(env));
      }
    } catch (MirrorNodeSettings.Invalid invalid) {
      out.println(invalid.getMessage());
      return NOT_LIVE;
    }
    try {
      URI ready = URI.create("http://" + host + ":" + port + "/live");
      HttpURLConnection connection =
          (HttpURLConnection) ready.toURL().openConnection(Proxy.NO_PROXY);
      connection.setConnectTimeout(3000);
      connection.setReadTimeout(5000);
      int status = connection.getResponseCode();
      InputStream body = status < 400 ? connection.getInputStream() : connection.getErrorStream();
      String text = "";
      if (body != null) {
        try (body) {
          text = new String(body.readNBytes(512)).strip();
        }
      }
      out.println(status + " " + text);
      return status == 200 ? LIVE : NOT_LIVE;
    } catch (IOException e) {
      out.println("no answer from " + host + ":" + port + ": " + e.getMessage());
      return NOT_LIVE;
    }
  }
}
