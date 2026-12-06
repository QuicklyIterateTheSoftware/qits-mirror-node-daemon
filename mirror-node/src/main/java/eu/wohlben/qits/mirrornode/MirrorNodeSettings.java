package eu.wohlben.qits.mirrornode;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Everything the mirror is told, read from the container environment the system runner hands it
 * (qits-3003's contract, widened by qits-3005's images kind), and nothing derived beyond defaults.
 *
 * <p><b>Two kinds, each switched on its own</b>: the git mirror ({@link #GIT}, on unless said
 * otherwise, so a runner that predates qits-3005 starts the same mirror it always did) and the image
 * cache ({@link #IMAGES}, off unless said). A kind's own variables are required only while it is on:
 * an images-only mirror needs no githost, events or projects url. The client and its token endpoint
 * stay required whichever kind is on, because the image cache answers the platform registry's Bearer
 * challenge with the same client. With neither kind on there is nothing to serve, and the start is
 * refused like a missing variable.
 *
 * <p><b>Read raw, never through SmallRye</b>, as qits-runner-toolkit's {@code RunnerSettings} reads
 * the runner's: the names are the runner's contract, an empty value means missing, and a binary
 * started with any required one missing exits {@link #MISCONFIGURED} with one sentence naming every
 * variable it lacks — which is what the release's QA step asserts by running it under {@code env
 * -i}.
 *
 * @param clientId the commissioned {@code node-mirror} client's id
 * @param clientSecret its secret; never logged, never handed to a git child
 * @param tokenUrl qits-idp's token endpoint, {@code https://idp.qits.<d>/idp/token}
 * @param audience the audience the token is asked for — {@code qits-platform}, as a runner asks
 * @param githostUrl the git base every repository is cloned from, {@code https://githost.qits.<d>/git};
 *     null while git is off
 * @param eventsUrl qits-events' origin, {@code https://events.qits.<d>}; null while git is off
 * @param projectsUrl qits-projects' origin, {@code https://projects.qits.<d>}; null while git is off
 * @param dataDir where the bare mirrors live, {@code <dataDir>/<projectId>/<repoName>.git}
 * @param bindAddress the one address the server listens on. The runner starts the container with
 *     {@code --network host} and passes the lease network's gateway, because that network is {@code
 *     enable_icc=false} (qits-2269) and a container on it could not reach a sibling; listening on
 *     the gateway alone keeps the mirror off every other interface of the node. {@code 0.0.0.0}
 *     when unset, for a developer's run and the suite.
 * @param port the smart-HTTP port; the runner passes 47380
 * @param syncParallelism how many clones and fetches run at once
 * @param git whether the git mirror runs: its listener, its sync and its event stream
 * @param images whether the image cache runs ({@link ImageHttpServer})
 * @param registryUrl the platform registry's origin, {@code https://registry.qits.<d>}, behind {@code
 *     /v2/r/}; null while images is off
 * @param imageMirrorUrl the platform image mirror's origin, {@code https://mirror.qits.<d>}, behind
 *     {@code /v2/m/<slug>/}; null while images is off
 * @param imagesBindAddress the image cache's own address. The runner passes the build network's
 *     gateway, because buildkitd on that network is the cache's only client; {@code 0.0.0.0} when
 *     unset
 * @param imagesPort the image cache's port, 47381
 * @param imagesDir where the cached blobs and manifests live, a volume of their own so either kind
 *     resets alone
 * @param imagesMaxBytes the cache's size above which the least-recently-read entries are evicted
 */
public record MirrorNodeSettings(
    String clientId,
    String clientSecret,
    URI tokenUrl,
    String audience,
    String githostUrl,
    String eventsUrl,
    String projectsUrl,
    Path dataDir,
    String bindAddress,
    int port,
    int syncParallelism,
    boolean git,
    boolean images,
    String registryUrl,
    String imageMirrorUrl,
    String imagesBindAddress,
    int imagesPort,
    Path imagesDir,
    long imagesMaxBytes) {

  public static final String PREFIX = "QITS_MIRROR_NODE_";
  public static final String CLIENT_ID = PREFIX + "CLIENT_ID";
  public static final String CLIENT_SECRET = PREFIX + "CLIENT_SECRET";
  public static final String TOKEN_URL = PREFIX + "TOKEN_URL";
  public static final String AUDIENCE = PREFIX + "AUDIENCE";
  public static final String GITHOST_URL = PREFIX + "GITHOST_URL";
  public static final String EVENTS_URL = PREFIX + "EVENTS_URL";
  public static final String PROJECTS_URL = PREFIX + "PROJECTS_URL";
  public static final String DATA_DIR = PREFIX + "DATA_DIR";
  public static final String BIND_ADDRESS = PREFIX + "BIND_ADDRESS";
  public static final String PORT = PREFIX + "PORT";
  public static final String SYNC_PARALLELISM = PREFIX + "SYNC_PARALLELISM";
  public static final String GIT = PREFIX + "GIT";
  public static final String IMAGES = PREFIX + "IMAGES";
  public static final String REGISTRY_URL = PREFIX + "REGISTRY_URL";
  public static final String IMAGE_MIRROR_URL = PREFIX + "IMAGE_MIRROR_URL";
  public static final String IMAGES_BIND_ADDRESS = PREFIX + "IMAGES_BIND_ADDRESS";
  public static final String IMAGES_PORT = PREFIX + "IMAGES_PORT";
  public static final String IMAGES_DIR = PREFIX + "IMAGES_DIR";
  public static final String IMAGES_MAX_BYTES = PREFIX + "IMAGES_MAX_BYTES";

  /** The exit code of a start refused for its environment, the runner toolkit's {@code 2}. */
  public static final int MISCONFIGURED = 2;

  /** qits-system's {@code TargetAddresses.AUDIENCE}: every platform token carries it. */
  public static final String DEFAULT_AUDIENCE = "qits-platform";

  public static final String DEFAULT_DATA_DIR = "/var/lib/qits-mirror-node";
  public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
  public static final int DEFAULT_PORT = 8080;

  /** Git on unless said otherwise: a runner from before qits-3005 sets neither switch. */
  public static final boolean DEFAULT_GIT = true;

  public static final boolean DEFAULT_IMAGES = false;
  public static final int DEFAULT_IMAGES_PORT = 47381;
  public static final String DEFAULT_IMAGES_DIR = "/var/lib/qits-mirror-node-images";

  /**
   * 20 GiB: buildkitd's own {@code gcpolicy maxUsedSpace} on the node ({@code BuildPlane}), so the
   * cache holds what the builder's store may have evicted, and no more than a node gave it already.
   */
  public static final long DEFAULT_IMAGES_MAX_BYTES = 20L * 1024 * 1024 * 1024;

  /**
   * Two: the ticket's bound. A clone is network-bound on the node's link and CPU-bound in githost's
   * pack preparation (qits-3009), and a wider fan-out only queues the same bytes at githost.
   */
  public static final int DEFAULT_SYNC_PARALLELISM = 2;

  /** A start refused for its environment, with the sentence to log. */
  public static final class Invalid extends Exception {
    public Invalid(String message) {
      super(message, null, false, false);
    }
  }

  public static MirrorNodeSettings parse(Function<String, String> env) throws Invalid {
    boolean git = git(env);
    boolean images = images(env);
    if (!git && !images) {
      throw new Invalid(
          "neither " + GIT + " nor " + IMAGES + " is on, so there is nothing to serve");
    }
    List<String> missing = new ArrayList<>();
    String clientId = required(env, CLIENT_ID, missing);
    String clientSecret = required(env, CLIENT_SECRET, missing);
    String tokenUrl = required(env, TOKEN_URL, missing);
    String githostUrl = git ? required(env, GITHOST_URL, missing) : null;
    String eventsUrl = git ? required(env, EVENTS_URL, missing) : null;
    String projectsUrl = git ? required(env, PROJECTS_URL, missing) : null;
    String registryUrl = images ? required(env, REGISTRY_URL, missing) : null;
    String imageMirrorUrl = images ? required(env, IMAGE_MIRROR_URL, missing) : null;
    if (!missing.isEmpty()) {
      throw new Invalid("the environment does not set " + String.join(", ", missing));
    }
    String audience = optional(env, AUDIENCE);
    String dataDir = optional(env, DATA_DIR);
    String imagesDir = optional(env, IMAGES_DIR);
    String bindAddress = bindAddress(env);
    int port = port(env);
    String imagesBindAddress = imagesBindAddress(env);
    int imagesPort = imagesPort(env);
    if (git && images && port == imagesPort && overlap(bindAddress, imagesBindAddress)) {
      throw new Invalid(
          PORT + " and " + IMAGES_PORT + " are both " + port + " on overlapping addresses");
    }
    return new MirrorNodeSettings(
        clientId,
        clientSecret,
        URI.create(url(TOKEN_URL, tokenUrl)),
        audience == null ? DEFAULT_AUDIENCE : audience,
        git ? url(GITHOST_URL, githostUrl) : null,
        git ? url(EVENTS_URL, eventsUrl) : null,
        git ? url(PROJECTS_URL, projectsUrl) : null,
        Path.of(dataDir == null ? DEFAULT_DATA_DIR : dataDir),
        bindAddress,
        port,
        positive(env, SYNC_PARALLELISM, DEFAULT_SYNC_PARALLELISM),
        git,
        images,
        images ? url(REGISTRY_URL, registryUrl) : null,
        images ? url(IMAGE_MIRROR_URL, imageMirrorUrl) : null,
        imagesBindAddress,
        imagesPort,
        Path.of(imagesDir == null ? DEFAULT_IMAGES_DIR : imagesDir),
        positiveLong(env, IMAGES_MAX_BYTES, DEFAULT_IMAGES_MAX_BYTES));
  }

  /** Whether the git mirror runs; alone, for {@code probe}. */
  public static boolean git(Function<String, String> env) throws Invalid {
    return flag(env, GIT, DEFAULT_GIT);
  }

  /** Whether the image cache runs; alone, for {@code probe}. */
  public static boolean images(Function<String, String> env) throws Invalid {
    return flag(env, IMAGES, DEFAULT_IMAGES);
  }

  /** The image cache's bind address alone, for {@code probe}; {@code 0.0.0.0} when unset. */
  public static String imagesBindAddress(Function<String, String> env) throws Invalid {
    return address(env, IMAGES_BIND_ADDRESS);
  }

  /** The image cache's port alone, for {@code probe}; {@link #DEFAULT_IMAGES_PORT} when unset. */
  public static int imagesPort(Function<String, String> env) throws Invalid {
    return portOf(env, IMAGES_PORT, DEFAULT_IMAGES_PORT);
  }

  /** The bind address alone, for {@code probe}; {@link #DEFAULT_BIND_ADDRESS} when unset. */
  public static String bindAddress(Function<String, String> env) throws Invalid {
    return address(env, BIND_ADDRESS);
  }

  private static String address(Function<String, String> env, String name) throws Invalid {
    String value = optional(env, name);
    if (value == null) {
      return DEFAULT_BIND_ADDRESS;
    }
    if (!value.matches("[0-9A-Fa-f.:]+")) {
      throw new Invalid(name + " is not an IP address: " + value);
    }
    return value;
  }

  /** Two bind addresses one port cannot serve both of: the same, or either every interface. */
  private static boolean overlap(String a, String b) {
    return a.equals(b) || wildcard(a) || wildcard(b);
  }

  private static boolean wildcard(String address) {
    return "0.0.0.0".equals(address) || "::".equals(address) || "[::]".equals(address);
  }

  /**
   * Where {@code probe} asks: the bind address itself, or the loopback when the server listens on
   * every interface — the address a request from inside the container reaches it on either way.
   */
  public static String probeHost(String bindAddress) {
    return switch (bindAddress) {
      case "0.0.0.0" -> "127.0.0.1";
      case "::", "[::]" -> "[::1]";
      default -> bindAddress.contains(":") && !bindAddress.startsWith("[")
          ? "[" + bindAddress + "]"
          : bindAddress;
    };
  }

  /**
   * The port alone, for {@code probe}: the healthcheck runs inside the same container with the same
   * environment, but must not need the credentials to ask whether the server is ready.
   */
  public static int port(Function<String, String> env) throws Invalid {
    return portOf(env, PORT, DEFAULT_PORT);
  }

  private static int portOf(Function<String, String> env, String name, int fallback)
      throws Invalid {
    int port = positive(env, name, fallback);
    if (port > 65535) {
      throw new Invalid(name + " is not a port: " + port);
    }
    return port;
  }

  /** Never the secret: this is what a log line may say about the settings. */
  @Override
  public String toString() {
    return "MirrorNodeSettings[clientId="
        + clientId
        + ", tokenUrl="
        + tokenUrl
        + ", githostUrl="
        + githostUrl
        + ", eventsUrl="
        + eventsUrl
        + ", projectsUrl="
        + projectsUrl
        + ", dataDir="
        + dataDir
        + ", bindAddress="
        + bindAddress
        + ", port="
        + port
        + ", syncParallelism="
        + syncParallelism
        + ", git="
        + git
        + ", images="
        + images
        + ", registryUrl="
        + registryUrl
        + ", imageMirrorUrl="
        + imageMirrorUrl
        + ", imagesBindAddress="
        + imagesBindAddress
        + ", imagesPort="
        + imagesPort
        + ", imagesDir="
        + imagesDir
        + ", imagesMaxBytes="
        + imagesMaxBytes
        + "]";
  }

  private static String required(Function<String, String> env, String name, List<String> missing) {
    String value = optional(env, name);
    if (value == null) {
      missing.add(name);
    }
    return value;
  }

  private static String optional(Function<String, String> env, String name) {
    String value = env.apply(name);
    return value == null || value.isBlank() ? null : value.strip();
  }

  /** An http(s) url without its trailing slashes, so every path is joined with exactly one. */
  static String url(String name, String value) throws Invalid {
    String trimmed = value;
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException malformed) {
      throw new Invalid(name + " is not a url: " + malformed.getMessage());
    }
    if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
        || uri.getHost() == null) {
      throw new Invalid(name + " must be an http or https url with a host");
    }
    return trimmed;
  }

  private static int positive(Function<String, String> env, String name, int fallback)
      throws Invalid {
    String value = optional(env, name);
    if (value == null) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(value);
      if (parsed < 1) {
        throw new Invalid(name + " must be at least 1: " + value);
      }
      return parsed;
    } catch (NumberFormatException notANumber) {
      throw new Invalid(name + " is not a number: " + value);
    }
  }

  private static long positiveLong(Function<String, String> env, String name, long fallback)
      throws Invalid {
    String value = optional(env, name);
    if (value == null) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(value);
      if (parsed < 1) {
        throw new Invalid(name + " must be at least 1: " + value);
      }
      return parsed;
    } catch (NumberFormatException notANumber) {
      throw new Invalid(name + " is not a number: " + value);
    }
  }

  /** {@code true} or {@code false}, any case; anything else refuses the start, never a guess. */
  private static boolean flag(Function<String, String> env, String name, boolean fallback)
      throws Invalid {
    String value = optional(env, name);
    if (value == null) {
      return fallback;
    }
    if ("true".equalsIgnoreCase(value)) {
      return true;
    }
    if ("false".equalsIgnoreCase(value)) {
      return false;
    }
    throw new Invalid(name + " must be true or false: " + value);
  }
}
