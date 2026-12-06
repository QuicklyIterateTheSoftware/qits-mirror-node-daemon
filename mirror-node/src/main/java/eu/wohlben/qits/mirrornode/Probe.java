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
 * for {@code /ready} on {@code $QITS_MIRROR_NODE_BIND_ADDRESS:$QITS_MIRROR_NODE_PORT} while git is
 * on, and on {@code $QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS:$QITS_MIRROR_NODE_IMAGES_PORT} when it is
 * off — {@code /ready} lives on the git listener while there is one, and moves to the image listener
 * otherwise ({@link Readiness}). The loopback when the bind address is {@code 0.0.0.0}; the
 * container shares the host's network, so the bind address is where the server is. It exits {@code
 * 0} on a 200, {@code 1} on anything else — Docker's healthy and unhealthy, which is what the system
 * runner reads the mirror's readiness from. The binary's own probe rather than {@code curl}, so the image needs no
 * HTTP client beside the daemon.
 *
 * <p>Answered before Quarkus starts ({@link Main#main}): a probe every few seconds must not boot an
 * application, and must not need the credentials the daemon itself needs.
 */
final class Probe {

  static final int READY = 0;
  static final int NOT_READY = 1;

  private Probe() {}

  static int run(Function<String, String> env, PrintStream out) {
    int port;
    String host;
    try {
      if (MirrorNodeSettings.git(env)) {
        port = MirrorNodeSettings.port(env);
        host = MirrorNodeSettings.probeHost(MirrorNodeSettings.bindAddress(env));
      } else {
        port = MirrorNodeSettings.imagesPort(env);
        host = MirrorNodeSettings.probeHost(MirrorNodeSettings.imagesBindAddress(env));
      }
    } catch (MirrorNodeSettings.Invalid invalid) {
      out.println(invalid.getMessage());
      return NOT_READY;
    }
    try {
      URI ready = URI.create("http://" + host + ":" + port + "/ready");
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
      return status == 200 ? READY : NOT_READY;
    } catch (IOException e) {
      out.println("no answer from " + host + ":" + port + ": " + e.getMessage());
      return NOT_READY;
    }
  }
}
