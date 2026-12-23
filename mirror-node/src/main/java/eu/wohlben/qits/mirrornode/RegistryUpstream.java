package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The image cache's one way out: a registry request to the platform registry or the image mirror,
 * with the distribution spec's token auth answered and redirects followed. {@code java.net.http},
 * blocking, as {@link Bearer} — every caller is one of {@link ImageHttpServer}'s worker threads.
 *
 * <p><b>The challenge, not the idp.</b> Both upstreams sit behind the public edge, which answers an
 * unauthenticated {@code /v2/} request with {@code 401} and {@code WWW-Authenticate: Bearer
 * realm="https://<host>/token",service="…"}. The cache answers it as any registry client does: a
 * {@code GET} of the realm with {@code service} and {@code scope}, authenticated with HTTP Basic of
 * the node-mirror client's id and secret — the pair git uses, whose {@code qits:agent} role the
 * edge accepts on both hosts. Here Basic is exactly right, unlike at the idp ({@link Bearer}'s
 * note): the edge's realm is the door that takes it. The answer's {@code token} (or {@code
 * access_token}) is held per upstream host until shortly before {@code expires_in}, 60 s when the
 * realm does not say, and the request is retried once with it. A request with a held token that is
 * refused all the same drops it and mints again, once.
 *
 * <p><b>Redirects are followed by hand</b> ({@link HttpClient.Redirect#NEVER} on the shared
 * client), at most {@link #MAX_REDIRECTS}: a blob may be answered with a redirect to its storage,
 * and the bearer must not follow it to a different host. Same scheme, host and port keeps it;
 * anything else gets the request without {@code Authorization}.
 *
 * <p><b>A dropped upstream is retried, for up to {@link #RETRY_BUDGET}</b> (qits-4731). Both
 * upstreams are reached through the node's tunnel to the edge, and a stop-first rollout of the
 * gateway resets that tunnel for a few seconds. Answering the first connection failure with a 502
 * failed every image build on the node: BuildKit's fall-through to the origin rides the same
 * tunnel, so falling through only meets the same reset. So {@link #send} repeats the whole exchange
 * — redirects, challenge and mint — after a failure the next attempt may not see: an {@link
 * IOException} of {@link HttpClient#send} itself (refused, reset, timed out, closed before
 * headers), or a 502, 503 or 504 from the registry or its token realm. It backs off from {@link
 * #FIRST_BACKOFF_MILLIS} doubling to {@link #MAX_BACKOFF_MILLIS}, starts no attempt once the budget
 * has passed since the first began, and then hands the caller the last outcome unchanged. Every
 * other answer is final at once — a 404 or a 403 will not change in 30 s, and a 401 already had its
 * one re-mint — as is a {@link Refused} this class raises itself. Only the exchange up to the
 * headers is retried: a body that breaks after its status reached a client is the caller's, and
 * cannot be taken back. Tags are still never answered from cache; the retry only waits for upstream
 * to answer.
 *
 * <p>Neither the secret nor a token is ever logged or put in an exception's message.
 */
final class RegistryUpstream {

  static final int MAX_REDIRECTS = 5;

  /** {@code expires_in} when the realm does not say: the distribution spec's own default. */
  static final long DEFAULT_LIFETIME_SECONDS = 60;

  /** How long a request may take to answer its headers; a body's pace is the caller's. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

  /**
   * How long after its first attempt {@link #send} still starts another after a transient failure:
   * long enough to outlast a gateway rollout's tunnel reset, short enough that a node whose
   * upstream is really gone fails its build within a minute rather than hanging it.
   */
  static final Duration RETRY_BUDGET = Duration.ofSeconds(30);

  static final long FIRST_BACKOFF_MILLIS = 500;

  static final long MAX_BACKOFF_MILLIS = 5_000;

  private static final Logger LOG = Logger.getLogger(RegistryUpstream.class);

  private static final Pattern PARAM =
      Pattern.compile("([A-Za-z_]+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]*))");

  private final HttpClient http;
  private final String clientId;
  private final String clientSecret;
  private final LongSupplier nowMillis;
  private final Sleeper sleeper;
  private final long budgetMillis;
  private final Map<String, Held> tokens = new ConcurrentHashMap<>();

  private record Held(String token, long refreshAtMillis) {}

  /** The wait between attempts, a seam so a test needs no real clock: {@code Thread::sleep}. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  /**
   * A failure this class concluded itself — too many redirects, a malformed redirect or realm, a
   * realm that refused or answered no token. Asking again gets the same answer, so it is never
   * retried.
   */
  static final class Refused extends IOException {
    Refused(String message) {
      super(message);
    }
  }

  /**
   * {@code budget} is {@link #RETRY_BUDGET} in production; {@code nowMillis} measures both it and a
   * token's lifetime.
   */
  RegistryUpstream(
      HttpClient http,
      String clientId,
      String clientSecret,
      LongSupplier nowMillis,
      Sleeper sleeper,
      Duration budget) {
    this.http = http;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.nowMillis = nowMillis;
    this.sleeper = sleeper;
    this.budgetMillis = budget.toMillis();
  }

  /**
   * {@code method} ({@code GET} or {@code HEAD}) of {@code uri}, with {@code headers}: the final
   * answer after auth, redirects and the retries of a transient failure, its body still to be read
   * — or closed — by the caller. When the budget is spent, the last answer or the last exception.
   */
  HttpResponse<InputStream> send(String method, URI uri, Map<String, List<String>> headers)
      throws IOException, InterruptedException {
    long started = nowMillis.getAsLong();
    long backoff = FIRST_BACKOFF_MILLIS;
    for (int attempt = 1; ; attempt++) {
      HttpResponse<InputStream> response = null;
      IOException failure = null;
      try {
        response = exchange(method, uri, headers);
      } catch (Refused refused) {
        throw refused;
      } catch (IOException e) {
        failure = e;
      }
      if (response != null && !isTransient(response.statusCode())) {
        return response;
      }
      String outcome =
          response != null ? "answered " + response.statusCode() : "failed: " + describe(failure);
      long elapsed = nowMillis.getAsLong() - started;
      if (elapsed >= budgetMillis) {
        LOG.warnf(
            "%s %s, attempt %d, %s; giving up after %d ms",
            method, uri.getHost(), attempt, outcome, elapsed);
        if (response != null) {
          return response;
        }
        throw failure;
      }
      long delay = Math.min(backoff, budgetMillis - elapsed);
      LOG.infof(
          "%s %s, attempt %d, %s; retrying in %d ms",
          method, uri.getHost(), attempt, outcome, delay);
      if (response != null) {
        response.body().close();
      }
      sleeper.sleep(delay);
      backoff = Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
    }
  }

  /** A status the next attempt may well not see: the edge or a gateway without its backend. */
  static boolean isTransient(int status) {
    return status == 502 || status == 503 || status == 504;
  }

  private static String describe(IOException e) {
    String message = e.getMessage();
    return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
  }

  /** One attempt: the request with a held token, and the challenge answered once. */
  private HttpResponse<InputStream> exchange(
      String method, URI uri, Map<String, List<String>> headers)
      throws IOException, InterruptedException {
    String authority = authority(uri);
    Held held = tokens.get(authority);
    String token =
        held != null && nowMillis.getAsLong() < held.refreshAtMillis() ? held.token() : null;
    HttpResponse<InputStream> response = follow(method, uri, headers, token);
    if (response.statusCode() != 401) {
      return response;
    }
    Optional<Map<String, String>> challenge =
        response.headers().allValues("WWW-Authenticate").stream()
            .map(RegistryUpstream::bearerChallenge)
            .flatMap(Optional::stream)
            .findFirst();
    if (challenge.isEmpty()) {
      return response;
    }
    response.body().close();
    tokens.remove(authority);
    String minted = mint(authority, challenge.get());
    return follow(method, uri, headers, minted);
  }

  /** One request and the redirects after it; the bearer only where it was minted for. */
  private HttpResponse<InputStream> follow(
      String method, URI uri, Map<String, List<String>> headers, String token)
      throws IOException, InterruptedException {
    String origin = authority(uri);
    URI target = uri;
    for (int hop = 0; ; hop++) {
      HttpRequest.Builder request =
          HttpRequest.newBuilder(target)
              .timeout(REQUEST_TIMEOUT)
              .method(method, HttpRequest.BodyPublishers.noBody());
      headers.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
      if (token != null && origin.equals(authority(target))) {
        request.header("Authorization", "Bearer " + token);
      }
      HttpResponse<InputStream> response =
          http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
      int status = response.statusCode();
      Optional<String> location = response.headers().firstValue("Location");
      if (!isRedirect(status) || location.isEmpty()) {
        return response;
      }
      response.body().close();
      if (hop >= MAX_REDIRECTS) {
        throw new Refused("more than " + MAX_REDIRECTS + " redirects from " + uri.getHost());
      }
      try {
        target = target.resolve(location.get());
      } catch (IllegalArgumentException malformed) {
        throw new Refused("a redirect to a malformed location from " + target.getHost());
      }
      if (!"http".equals(target.getScheme()) && !"https".equals(target.getScheme())) {
        throw new Refused("a redirect to a non-http location from " + uri.getHost());
      }
    }
  }

  private static boolean isRedirect(int status) {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
  }

  /** The token the challenge's realm answers for the node-mirror client, held for its host. */
  private String mint(String authority, Map<String, String> challenge)
      throws IOException, InterruptedException {
    String realm = challenge.get("realm");
    URI realmUri;
    try {
      realmUri = URI.create(realm);
    } catch (IllegalArgumentException malformed) {
      throw new Refused("the challenge from " + authority + " names a malformed realm");
    }
    if (!"http".equals(realmUri.getScheme()) && !"https".equals(realmUri.getScheme())) {
      throw new Refused("the challenge from " + authority + " names a non-http realm");
    }
    StringBuilder query = new StringBuilder();
    for (String name : List.of("service", "scope")) {
      String value = challenge.get(name);
      if (value != null && !value.isEmpty()) {
        query.append(query.isEmpty() ? "" : "&").append(name).append('=').append(form(value));
      }
    }
    URI tokenUri =
        query.isEmpty() ? realmUri : URI.create(realm + (realm.contains("?") ? "&" : "?") + query);
    String basic =
        Base64.getEncoder()
            .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
    long requestedAt = nowMillis.getAsLong();
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(tokenUri)
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Basic " + basic)
                .header("Accept", "application/json")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      String message =
          "the token realm of "
              + authority
              + " answered "
              + response.statusCode()
              + " for "
              + clientId;
      // A gateway without its backend may answer the next attempt; a refusal will not.
      throw isTransient(response.statusCode()) ? new IOException(message) : new Refused(message);
    }
    JsonObject json;
    try {
      json = new JsonObject(response.body());
    } catch (RuntimeException notJson) {
      throw new Refused("the token realm of " + authority + " answered something not JSON");
    }
    String minted = json.getString("token");
    if (minted == null || minted.isBlank()) {
      minted = json.getString("access_token");
    }
    if (minted == null || minted.isBlank()) {
      throw new Refused("the token realm of " + authority + " answered without a token");
    }
    long lifetime;
    try {
      lifetime = json.getLong("expires_in", DEFAULT_LIFETIME_SECONDS);
    } catch (ClassCastException notANumber) {
      lifetime = DEFAULT_LIFETIME_SECONDS;
    }
    if (lifetime < 1) {
      lifetime = DEFAULT_LIFETIME_SECONDS;
    }
    long margin = Math.min(Bearer.MARGIN_SECONDS, lifetime / 5);
    tokens.put(authority, new Held(minted, requestedAt + (lifetime - margin) * 1000L));
    return minted;
  }

  /** {@code Bearer k="v",k2="v2"}'s parameters, keys lower-cased; empty for any other scheme. */
  static Optional<Map<String, String>> bearerChallenge(String header) {
    String trimmed = header.strip();
    if (trimmed.length() < 7 || !trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return Optional.empty();
    }
    Map<String, String> params = new HashMap<>();
    Matcher matcher = PARAM.matcher(trimmed.substring(7));
    while (matcher.find()) {
      String value = matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
      params.put(matcher.group(1).toLowerCase(Locale.ROOT), value);
    }
    return params.containsKey("realm") ? Optional.of(params) : Optional.empty();
  }

  /** The key a token is held under, and the test of whether a redirect stays on its origin. */
  static String authority(URI uri) {
    int port = uri.getPort();
    if (port < 0) {
      port = "https".equals(uri.getScheme()) ? 443 : 80;
    }
    return uri.getScheme()
        + "://"
        + String.valueOf(uri.getHost()).toLowerCase(Locale.ROOT)
        + ":"
        + port;
  }

  private static String form(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
