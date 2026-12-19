package eu.wohlben.qits.mirrornode;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Everything the mirror is told, read from the container environment the system runner hands it
 * (qits-3003's contract), and nothing derived beyond defaults.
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
 * @param git whether the git part runs ({@code QITS_MIRROR_NODE_GIT}, on unless set to {@code
 *     false}, so a container started before the artifacts part existed is unchanged)
 * @param artifacts whether the artifacts part runs ({@code QITS_MIRROR_NODE_ARTIFACTS}, off unless
 *     set to {@code true}; qits-3004)
 * @param images whether the images part runs ({@code QITS_MIRROR_NODE_IMAGES}, off unless set to
 *     {@code true}; qits-3005): the OCI pull-through cache for the node's buildkitd, on a listener of
 *     its own ({@link ImageHttpServer})
 * @param githostUrl the git base every repository is cloned from, {@code
 *     https://githost.qits.<d>/git}; null when git is off
 * @param eventsUrl qits-events' origin, {@code https://events.qits.<d>}; null when git is off
 * @param projectsUrl qits-projects' origin, {@code https://projects.qits.<d>}; null when git is off
 * @param dataDir where the bare mirrors live, {@code <dataDir>/<projectId>/<repoName>.git}
 * @param registryUrl qits-artifacts' origin, {@code https://registry.qits.<d>}, shared by the
 *     artifacts part and the images part ({@code /v2/r/}); null when both are off
 * @param mirrorUrl qits-mirror's origin, {@code https://mirror.qits.<d>}; null when artifacts is off
 * @param goModulePrefix the platform's Go module prefix, {@code qits.<d>}, as qits-artifacts' {@code
 *     qits.artifacts.go.internal-module-prefix} names it (qits-3357): a hosted Go lookup for any
 *     other module is answered 404 by the node. Optional and never derived from a host name: null
 *     when unset or artifacts is off, and every lookup is then forwarded
 * @param artifactsDir where cached package files live, {@code <artifactsDir>/registry|mirror/<path>}
 * @param artifactsMirrorMaxBytes the artifacts part's {@code mirror/} cap ({@code
 *     QITS_MIRROR_NODE_ARTIFACTS_MIRROR_MAX_BYTES}, qits-3672): over it the least-recently-read
 *     third-party files are evicted down to 90 % of it
 * @param imageMirrorUrl qits-mirror's origin for images, {@code https://mirror.qits.<d>}, behind
 *     {@code /v2/m/<slug>/}; null when images is off. Its own variable rather than {@code MIRROR_URL}:
 *     the runner's images contract names it, and each part stays switchable alone
 * @param imagesDir where cached blobs and manifests live, a volume of its own so either part resets
 *     alone
 * @param imagesMaxBytes the image cache's size above which the least-recently-read are evicted
 * @param bindAddress the one address the server listens on. The runner starts the container with
 *     {@code --network host} and passes the lease network's gateway, because that network is {@code
 *     enable_icc=false} (qits-2269) and a container on it could not reach a sibling; listening on
 *     the gateway alone keeps the mirror off every other interface of the node. {@code 0.0.0.0}
 *     when unset, for a developer's run and the suite.
 * @param port the smart-HTTP port; the runner passes 47380
 * @param syncParallelism how many clones and fetches run at once
 * @param imagesBindAddress the images listener's one address. The runner passes the build network's
 *     gateway, because buildkitd on that network is the cache's only client; {@code 0.0.0.0} when
 *     unset
 * @param imagesPort the images listener's port, 47381
 * @param inventoryInterval how long after one inventory sync ends the next begins ({@code
 *     QITS_MIRROR_NODE_INVENTORY_INTERVAL}, qits-3020): {@code 6h} unless set; {@code 90s}, {@code
 *     30m}, {@code 6h}, {@code 1d} or an ISO-8601 duration ({@code PT6H}). The first runs at start.
 */
public record MirrorNodeSettings(
    String clientId,
    String clientSecret,
    URI tokenUrl,
    String audience,
    boolean git,
    boolean artifacts,
    boolean images,
    String githostUrl,
    String eventsUrl,
    String projectsUrl,
    Path dataDir,
    String registryUrl,
    String mirrorUrl,
    String goModulePrefix,
    Path artifactsDir,
    long artifactsMirrorMaxBytes,
    String imageMirrorUrl,
    Path imagesDir,
    long imagesMaxBytes,
    String bindAddress,
    int port,
    int syncParallelism,
    String imagesBindAddress,
    int imagesPort,
    Duration inventoryInterval) {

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
  public static final String ARTIFACTS = PREFIX + "ARTIFACTS";
  public static final String REGISTRY_URL = PREFIX + "REGISTRY_URL";
  public static final String MIRROR_URL = PREFIX + "MIRROR_URL";
  public static final String ARTIFACTS_DIR = PREFIX + "ARTIFACTS_DIR";
  public static final String GO_MODULE_PREFIX = PREFIX + "GO_MODULE_PREFIX";
  public static final String ARTIFACTS_MIRROR_MAX_BYTES = PREFIX + "ARTIFACTS_MIRROR_MAX_BYTES";
  public static final String IMAGES = PREFIX + "IMAGES";
  public static final String IMAGE_MIRROR_URL = PREFIX + "IMAGE_MIRROR_URL";
  public static final String IMAGES_DIR = PREFIX + "IMAGES_DIR";
  public static final String IMAGES_MAX_BYTES = PREFIX + "IMAGES_MAX_BYTES";
  public static final String IMAGES_BIND_ADDRESS = PREFIX + "IMAGES_BIND_ADDRESS";
  public static final String IMAGES_PORT = PREFIX + "IMAGES_PORT";
  public static final String INVENTORY_INTERVAL = PREFIX + "INVENTORY_INTERVAL";

  /** The exit code of a start refused for its environment, the runner toolkit's {@code 2}. */
  public static final int MISCONFIGURED = 2;

  /** qits-system's {@code TargetAddresses.AUDIENCE}: every platform token carries it. */
  public static final String DEFAULT_AUDIENCE = "qits-platform";

  public static final String DEFAULT_DATA_DIR = "/var/lib/qits-mirror-node";

  /** Where the runner mounts {@code qits-system-runner-mirror-artifacts-<id8>}. */
  public static final String DEFAULT_ARTIFACTS_DIR = "/var/lib/qits-mirror-node-artifacts";
  public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";

  /**
   * 20 GiB, as the image cache: Maven Central, npmjs and the Go proxy as the platform's builds use
   * them fit in a fraction of it, and a node's disk is shared by the lease workspaces, buildkitd's
   * store and the image cache besides — an uncapped third-party part was the one cache on the node
   * that only grew (qits-3672).
   */
  public static final long DEFAULT_ARTIFACTS_MIRROR_MAX_BYTES = 20L * 1024 * 1024 * 1024;
  public static final int DEFAULT_PORT = 8080;

  /** Where the runner mounts {@code qits-system-runner-mirror-images-<id8>}. */
  public static final String DEFAULT_IMAGES_DIR = "/var/lib/qits-mirror-node-images";

  /**
   * 20 GiB: buildkitd's own {@code gcpolicy maxUsedSpace} on the node ({@code BuildPlane}), so the
   * cache holds what the builder's store may have evicted, and no more than a node gave it already.
   */
  public static final long DEFAULT_IMAGES_MAX_BYTES = 20L * 1024 * 1024 * 1024;

  public static final int DEFAULT_IMAGES_PORT = 47381;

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
    boolean artifacts = artifacts(env);
    boolean images = images(env);
    if (!git && !artifacts && !images) {
      throw new Invalid(
          GIT + ", " + ARTIFACTS + " and " + IMAGES + " are all false: there is nothing to serve");
    }
    List<String> missing = new ArrayList<>();
    String clientId = required(env, CLIENT_ID, missing);
    String clientSecret = required(env, CLIENT_SECRET, missing);
    String tokenUrl = required(env, TOKEN_URL, missing);
    String githostUrl = git ? required(env, GITHOST_URL, missing) : null;
    String eventsUrl = git ? required(env, EVENTS_URL, missing) : null;
    String projectsUrl = git ? required(env, PROJECTS_URL, missing) : null;
    String registryUrl = artifacts || images ? required(env, REGISTRY_URL, missing) : null;
    String mirrorUrl = artifacts ? optional(env, MIRROR_URL) : null;
    String imageMirrorUrl = images ? optional(env, IMAGE_MIRROR_URL) : null;
    if (!missing.isEmpty()) {
      throw new Invalid("the environment does not set " + String.join(", ", missing));
    }
    String audience = optional(env, AUDIENCE);
    String dataDir = optional(env, DATA_DIR);
    String artifactsDir = optional(env, ARTIFACTS_DIR);
    String goModulePrefix = artifacts ? goModulePrefix(env) : null;
    String imagesDir = optional(env, IMAGES_DIR);
    String bindAddress = bindAddress(env);
    int port = port(env);
    String imagesBindAddress = imagesBindAddress(env);
    int imagesPort = imagesPort(env);
    if ((git || artifacts)
        && images
        && port == imagesPort
        && overlap(bindAddress, imagesBindAddress)) {
      throw new Invalid(
          PORT + " and " + IMAGES_PORT + " are both " + port + " on overlapping addresses");
    }
    String resolvedRegistry = registryUrl != null ? url(REGISTRY_URL, registryUrl) : null;
    String resolvedMirror = resolvedRegistry;
    if (artifacts && mirrorUrl != null) {
      url(MIRROR_URL, mirrorUrl);
    }
    String resolvedImageMirror = resolvedRegistry;
    if (images && imageMirrorUrl != null) {
      url(IMAGE_MIRROR_URL, imageMirrorUrl);
    }
    return new MirrorNodeSettings(
        clientId,
        clientSecret,
        URI.create(url(TOKEN_URL, tokenUrl)),
        audience == null ? DEFAULT_AUDIENCE : audience,
        git,
        artifacts,
        images,
        git ? url(GITHOST_URL, githostUrl) : null,
        git ? url(EVENTS_URL, eventsUrl) : null,
        git ? url(PROJECTS_URL, projectsUrl) : null,
        Path.of(dataDir == null ? DEFAULT_DATA_DIR : dataDir),
        resolvedRegistry,
        artifacts ? resolvedMirror : null,
        goModulePrefix,
        Path.of(artifactsDir == null ? DEFAULT_ARTIFACTS_DIR : artifactsDir),
        positiveLong(env, ARTIFACTS_MIRROR_MAX_BYTES, DEFAULT_ARTIFACTS_MIRROR_MAX_BYTES),
        images ? resolvedImageMirror : null,
        Path.of(imagesDir == null ? DEFAULT_IMAGES_DIR : imagesDir),
        positiveLong(env, IMAGES_MAX_BYTES, DEFAULT_IMAGES_MAX_BYTES),
        bindAddress,
        port,
        positive(env, SYNC_PARALLELISM, DEFAULT_SYNC_PARALLELISM),
        imagesBindAddress,
        imagesPort,
        inventoryInterval(env));
  }

  private static final java.util.regex.Pattern SHORT_DURATION =
      java.util.regex.Pattern.compile("(\\d+)([smhd])");

  /** {@link #INVENTORY_INTERVAL}: {@code <n>s|m|h|d} or ISO-8601, at least a second. */
  static Duration inventoryInterval(Function<String, String> env) throws Invalid {
    String value = optional(env, INVENTORY_INTERVAL);
    if (value == null) {
      return InventorySync.DEFAULT_INTERVAL;
    }
    Duration interval;
    java.util.regex.Matcher shortForm = SHORT_DURATION.matcher(value);
    try {
      if (shortForm.matches()) {
        long amount = Long.parseLong(shortForm.group(1));
        interval =
            switch (shortForm.group(2)) {
              case "s" -> Duration.ofSeconds(amount);
              case "m" -> Duration.ofMinutes(amount);
              case "h" -> Duration.ofHours(amount);
              default -> Duration.ofDays(amount);
            };
      } else {
        interval = Duration.parse(value);
      }
    } catch (ArithmeticException | java.time.format.DateTimeParseException | NumberFormatException bad) {
      throw new Invalid(
          INVENTORY_INTERVAL + " is not a duration such as 6h, 30m or PT6H: " + value);
    }
    if (interval.compareTo(Duration.ofSeconds(1)) < 0) {
      throw new Invalid(INVENTORY_INTERVAL + " must be at least a second: " + value);
    }
    return interval;
  }

  /**
   * A Go module path's first element and any further ones, as go checks a module path: a host
   * name with a dot, in lower case, then path elements. The platform's prefix is {@code qits.<d>}.
   */
  private static final java.util.regex.Pattern MODULE_PREFIX =
      java.util.regex.Pattern.compile(
          "[a-z0-9-]+(\\.[a-z0-9-]+)+(/[A-Za-z0-9._~-]+)*");

  /** {@link #GO_MODULE_PREFIX} without trailing slashes; null when unset. */
  static String goModulePrefix(Function<String, String> env) throws Invalid {
    String value = optional(env, GO_MODULE_PREFIX);
    if (value == null) {
      return null;
    }
    while (value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    if (!MODULE_PREFIX.matcher(value).matches()) {
      throw new Invalid(
          GO_MODULE_PREFIX + " is not a Go module path such as qits.example.org: " + value);
    }
    return value;
  }

  /** Whether the git part runs; alone, for {@code probe}. */
  public static boolean git(Function<String, String> env) throws Invalid {
    return flag(env, GIT, true);
  }

  /** Whether the artifacts part runs; alone, for {@code probe}. */
  public static boolean artifacts(Function<String, String> env) throws Invalid {
    return flag(env, ARTIFACTS, false);
  }

  /** Whether the images part runs; alone, for {@code probe}. */
  public static boolean images(Function<String, String> env) throws Invalid {
    return flag(env, IMAGES, false);
  }

  /** The images listener's bind address alone, for {@code probe}; {@code 0.0.0.0} when unset. */
  public static String imagesBindAddress(Function<String, String> env) throws Invalid {
    String value = optional(env, IMAGES_BIND_ADDRESS);
    if (value == null) {
      return DEFAULT_BIND_ADDRESS;
    }
    if (!value.matches("[0-9A-Fa-f.:]+")) {
      throw new Invalid(IMAGES_BIND_ADDRESS + " is not an IP address: " + value);
    }
    return value;
  }

  /** The images listener's port alone, for {@code probe}; {@link #DEFAULT_IMAGES_PORT} when unset. */
  public static int imagesPort(Function<String, String> env) throws Invalid {
    int port = positive(env, IMAGES_PORT, DEFAULT_IMAGES_PORT);
    if (port > 65535) {
      throw new Invalid(IMAGES_PORT + " is not a port: " + port);
    }
    return port;
  }

  /** Two bind addresses one port cannot serve both of: the same, or either every interface. */
  private static boolean overlap(String a, String b) {
    return a.equals(b) || wildcard(a) || wildcard(b);
  }

  private static boolean wildcard(String address) {
    return "0.0.0.0".equals(address) || "::".equals(address) || "[::]".equals(address);
  }

  /** {@code true} or {@code false}, any case; unset or empty is {@code fallback}. */
  private static boolean flag(Function<String, String> env, String name, boolean fallback)
      throws Invalid {
    String value = optional(env, name);
    if (value == null) {
      return fallback;
    }
    return switch (value.toLowerCase(java.util.Locale.ROOT)) {
      case "true" -> true;
      case "false" -> false;
      default -> throw new Invalid(name + " must be true or false: " + value);
    };
  }

  /** The bind address alone, for {@code probe}; {@link #DEFAULT_BIND_ADDRESS} when unset. */
  public static String bindAddress(Function<String, String> env) throws Invalid {
    String value = optional(env, BIND_ADDRESS);
    if (value == null) {
      return DEFAULT_BIND_ADDRESS;
    }
    if (!value.matches("[0-9A-Fa-f.:]+")) {
      throw new Invalid(BIND_ADDRESS + " is not an IP address: " + value);
    }
    return value;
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
    int port = positive(env, PORT, DEFAULT_PORT);
    if (port > 65535) {
      throw new Invalid(PORT + " is not a port: " + port);
    }
    return port;
  }

  /**
   * The githost's origin for its APIs, {@code https://githost.qits.<d>}: {@link #githostUrl} without
   * its {@code /git} path (qits-3387). The githost serves {@code /git} and {@code /githost} on one
   * host, so the address the runner already passes names both, and no new variable is needed. A
   * git base that does not end in {@code /git} is taken as the origin itself. Null when git is off.
   */
  public String githostApiUrl() {
    if (githostUrl == null) {
      return null;
    }
    return githostUrl.endsWith("/git")
        ? githostUrl.substring(0, githostUrl.length() - "/git".length())
        : githostUrl;
  }

  /** Never the secret: this is what a log line may say about the settings. */
  @Override
  public String toString() {
    return "MirrorNodeSettings[clientId="
        + clientId
        + ", tokenUrl="
        + tokenUrl
        + ", git="
        + git
        + ", artifacts="
        + artifacts
        + ", images="
        + images
        + ", githostUrl="
        + githostUrl
        + ", eventsUrl="
        + eventsUrl
        + ", projectsUrl="
        + projectsUrl
        + ", dataDir="
        + dataDir
        + ", registryUrl="
        + registryUrl
        + ", mirrorUrl="
        + mirrorUrl
        + ", goModulePrefix="
        + goModulePrefix
        + ", artifactsDir="
        + artifactsDir
        + ", artifactsMirrorMaxBytes="
        + artifactsMirrorMaxBytes
        + ", imageMirrorUrl="
        + imageMirrorUrl
        + ", imagesDir="
        + imagesDir
        + ", imagesMaxBytes="
        + imagesMaxBytes
        + ", bindAddress="
        + bindAddress
        + ", port="
        + port
        + ", syncParallelism="
        + syncParallelism
        + ", imagesBindAddress="
        + imagesBindAddress
        + ", imagesPort="
        + imagesPort
        + ", inventoryInterval="
        + inventoryInterval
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
}
