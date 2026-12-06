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
 * <p>Neither the secret nor a token is ever logged or put in an exception's message.
 */
final class RegistryUpstream {

  static final int MAX_REDIRECTS = 5;

  /** {@code expires_in} when the realm does not say: the distribution spec's own default. */
  static final long DEFAULT_LIFETIME_SECONDS = 60;

  /** How long a request may take to answer its headers; a body's pace is the caller's. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

  private static final Pattern PARAM =
      Pattern.compile("([A-Za-z_]+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]*))");

  private final HttpClient http;
  private final String clientId;
  private final String clientSecret;
  private final LongSupplier nowMillis;
  private final Map<String, Held> tokens = new ConcurrentHashMap<>();

  private record Held(String token, long refreshAtMillis) {}

  RegistryUpstream(HttpClient http, String clientId, String clientSecret, LongSupplier nowMillis) {
    this.http = http;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.nowMillis = nowMillis;
  }

  /**
   * {@code method} ({@code GET} or {@code HEAD}) of {@code uri}, with {@code headers}: the final
   * answer after auth and redirects, its body still to be read — or closed — by the caller.
   */
  HttpResponse<InputStream> send(String method, URI uri, Map<String, List<String>> headers)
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
        throw new IOException("more than " + MAX_REDIRECTS + " redirects from " + uri.getHost());
      }
      try {
        target = target.resolve(location.get());
      } catch (IllegalArgumentException malformed) {
        throw new IOException("a redirect to a malformed location from " + target.getHost());
      }
      if (!"http".equals(target.getScheme()) && !"https".equals(target.getScheme())) {
        throw new IOException("a redirect to a non-http location from " + uri.getHost());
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
      throw new IOException("the challenge from " + authority + " names a malformed realm");
    }
    if (!"http".equals(realmUri.getScheme()) && !"https".equals(realmUri.getScheme())) {
      throw new IOException("the challenge from " + authority + " names a non-http realm");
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
      throw new IOException(
          "the token realm of "
              + authority
              + " answered "
              + response.statusCode()
              + " for "
              + clientId);
    }
    JsonObject json;
    try {
      json = new JsonObject(response.body());
    } catch (RuntimeException notJson) {
      throw new IOException("the token realm of " + authority + " answered something not JSON");
    }
    String minted = json.getString("token");
    if (minted == null || minted.isBlank()) {
      minted = json.getString("access_token");
    }
    if (minted == null || minted.isBlank()) {
      throw new IOException("the token realm of " + authority + " answered without a token");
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
