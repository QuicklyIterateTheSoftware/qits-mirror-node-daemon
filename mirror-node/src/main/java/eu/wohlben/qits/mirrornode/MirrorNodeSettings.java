package eu.wohlben.qits.mirrornode;

import java.net.URI;
import java.nio.file.Path;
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
 * @param githostUrl the git base every repository is cloned from, {@code https://githost.qits.<d>/git}
 * @param eventsUrl qits-events' origin, {@code https://events.qits.<d>}
 * @param projectsUrl qits-projects' origin, {@code https://projects.qits.<d>}
 * @param dataDir where the bare mirrors live, {@code <dataDir>/<projectId>/<repoName>.git}
 * @param bindAddress the one address the server listens on. The runner starts the container with
 *     {@code --network host} and passes the lease network's gateway, because that network is {@code
 *     enable_icc=false} (qits-2269) and a container on it could not reach a sibling; listening on
 *     the gateway alone keeps the mirror off every other interface of the node. {@code 0.0.0.0}
 *     when unset, for a developer's run and the suite.
 * @param port the smart-HTTP port; the runner passes 47380
 * @param syncParallelism how many clones and fetches run at once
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
    int syncParallelism) {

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

  /** The exit code of a start refused for its environment, the runner toolkit's {@code 2}. */
  public static final int MISCONFIGURED = 2;

  /** qits-system's {@code TargetAddresses.AUDIENCE}: every platform token carries it. */
  public static final String DEFAULT_AUDIENCE = "qits-platform";

  public static final String DEFAULT_DATA_DIR = "/var/lib/qits-mirror-node";
  public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
  public static final int DEFAULT_PORT = 8080;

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
    List<String> missing = new ArrayList<>();
    String clientId = required(env, CLIENT_ID, missing);
    String clientSecret = required(env, CLIENT_SECRET, missing);
    String tokenUrl = required(env, TOKEN_URL, missing);
    String githostUrl = required(env, GITHOST_URL, missing);
    String eventsUrl = required(env, EVENTS_URL, missing);
    String projectsUrl = required(env, PROJECTS_URL, missing);
    if (!missing.isEmpty()) {
      throw new Invalid("the environment does not set " + String.join(", ", missing));
    }
    String audience = optional(env, AUDIENCE);
    String dataDir = optional(env, DATA_DIR);
    return new MirrorNodeSettings(
        clientId,
        clientSecret,
        URI.create(url(TOKEN_URL, tokenUrl)),
        audience == null ? DEFAULT_AUDIENCE : audience,
        url(GITHOST_URL, githostUrl),
        url(EVENTS_URL, eventsUrl),
        url(PROJECTS_URL, projectsUrl),
        Path.of(dataDir == null ? DEFAULT_DATA_DIR : dataDir),
        bindAddress(env),
        port(env),
        positive(env, SYNC_PARALLELISM, DEFAULT_SYNC_PARALLELISM));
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
}
