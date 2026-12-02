package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * The mirror's access token: a {@code client_credentials} grant for its commissioned {@code
 * node-mirror} client, held in memory only and minted again before it expires — qits-runner-toolkit's
 * {@code Bearer}, blocking rather than on Vert.x because every caller here is a worker thread.
 *
 * <p><b>The client authenticates with {@code client_secret_post}</b>, its id and secret in the form
 * body, never with HTTP Basic: the mint goes through the public edge, which consumes a Basic {@code
 * Authorization} header as its own credential (the toolkit's measurement). The audience is asked for
 * explicitly, as a runner asks for it.
 *
 * <p>Never on disk and never logged. A git child gets it as an environment value scoped to the
 * githost url ({@link MirrorStore}), never in a repository's config.
 */
final class Bearer implements TokenSource {

  /** Refresh this long before {@code expires_in} runs out, capped at a fifth of the lifetime. */
  static final long MARGIN_SECONDS = 60;

  private final HttpClient http;
  private final URI tokenUrl;
  private final String clientId;
  private final String clientSecret;
  private final String audience;
  private final LongSupplier nowMillis;

  private String token;
  private long refreshAtMillis;

  Bearer(
      HttpClient http,
      URI tokenUrl,
      String clientId,
      String clientSecret,
      String audience,
      LongSupplier nowMillis) {
    this.http = http;
    this.tokenUrl = tokenUrl;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.audience = audience;
    this.nowMillis = nowMillis;
  }

  /** A token that is not about to expire: the cached one, or a fresh mint. */
  @Override
  public synchronized String token() throws IOException, InterruptedException {
    if (token != null && nowMillis.getAsLong() < refreshAtMillis) {
      return token;
    }
    StringBuilder body =
        new StringBuilder("grant_type=client_credentials")
            .append("&client_id=")
            .append(form(clientId))
            .append("&client_secret=")
            .append(form(clientSecret));
    if (audience != null && !audience.isBlank()) {
      body.append("&audience=").append(form(audience));
    }
    long requestedAt = nowMillis.getAsLong();
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(tokenUrl)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      // The body can echo the request; the status is what an operator can act on.
      throw new IOException(
          "the token endpoint answered " + response.statusCode() + " for " + clientId);
    }
    JsonObject json;
    try {
      json = new JsonObject(response.body());
    } catch (RuntimeException notJson) {
      throw new IOException("the token endpoint answered something that is not JSON");
    }
    String minted = json.getString("access_token");
    if (minted == null || minted.isBlank()) {
      throw new IOException("the token endpoint answered without an access_token");
    }
    long lifetime = json.getLong("expires_in", 300L);
    long margin = Math.min(MARGIN_SECONDS, lifetime / 5);
    token = minted;
    refreshAtMillis = requestedAt + (lifetime - margin) * 1000L;
    return minted;
  }

  /** Forget the cached token: a door answered 401 with it, so the next call mints again. */
  @Override
  public synchronized void invalidate() {
    token = null;
    refreshAtMillis = 0;
  }

  /** {@code application/x-www-form-urlencoded}, RFC 6749 appendix B. */
  private static String form(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
