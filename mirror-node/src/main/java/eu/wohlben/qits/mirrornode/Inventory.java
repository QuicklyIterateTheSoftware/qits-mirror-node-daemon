package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

/**
 * Reads one upstream inventory whole, page by page (qits-3020): qits-artifacts' {@code
 * /artifacts/api/inventory/files} and {@code /inventory/digests}, qits-mirror's {@code
 * /mirror/api/inventory/digests}. Each page is {@code {"<field>": ["..."], "next": "<cursor>"|null}};
 * the next page is asked with {@code ?after=<cursor>}, and {@code next: null} ends the read.
 *
 * <p><b>The answer is the whole list or nothing.</b> Any failure on any page — the upstream not
 * reached, a timeout, a status other than 200 (the 503 qits-artifacts answers while its store is
 * still being copied from the Java service included), a body that is not that shape, a cursor that
 * does not move — is {@link Incomplete}, and the caller deletes nothing on it. The first page is
 * asked with no query at all, so the upstream's own default page size applies.
 */
final class Inventory {

  /** What a read came to. */
  sealed interface Read permits Complete, Incomplete {}

  /** Every entry of every page. */
  record Complete(Set<String> entries, int pages) implements Read {}

  /** Why the read did not reach the end; nothing may be deleted on it. */
  record Incomplete(String reason) implements Read {}

  /** Far beyond any real inventory (5000 entries a page): a cursor loop ends here, not never. */
  static final int MAX_PAGES = 100_000;

  static final Duration TIMEOUT = Duration.ofSeconds(60);

  private final HttpClient http;
  private final TokenSource bearer;
  private final Duration timeout;

  Inventory(HttpClient http, TokenSource bearer, Duration timeout) {
    this.http = http;
    this.bearer = bearer;
    this.timeout = timeout;
  }

  /**
   * The inventory at {@code url} (origin and path, no query), whose entries are the strings in
   * each page's {@code field} array.
   */
  Read read(String url, String field) {
    Set<String> entries = new HashSet<>();
    String after = null;
    for (int pages = 1; pages <= MAX_PAGES; pages++) {
      String page =
          after == null ? url : url + "?after=" + URLEncoder.encode(after, StandardCharsets.UTF_8);
      HttpResponse<String> response;
      try {
        response = send(page);
        if (response.statusCode() == 401) {
          // A token revoked or rotated under a still-valid expiry: mint again once, then believe it.
          bearer.invalidate();
          response = send(page);
        }
      } catch (IOException e) {
        return new Incomplete(page + " could not be read (" + e.getMessage() + ")");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new Incomplete("the read of " + page + " was interrupted");
      } catch (RuntimeException e) {
        return new Incomplete(page + " could not be read (" + e + ")");
      }
      if (response.statusCode() != 200) {
        return new Incomplete(page + " answered " + response.statusCode() + message(response.body()));
      }
      JsonObject body;
      try {
        body = new JsonObject(response.body());
      } catch (RuntimeException notJson) {
        return new Incomplete(page + " answered something that is not a JSON object");
      }
      if (!(body.getValue(field) instanceof JsonArray list)) {
        return new Incomplete(page + " answered no " + field + " array");
      }
      for (Object entry : list) {
        if (!(entry instanceof String value) || value.isEmpty()) {
          return new Incomplete(page + " answered an entry that is not a string");
        }
        entries.add(value);
      }
      if (!body.containsKey("next")) {
        return new Incomplete(page + " answered no next cursor");
      }
      Object next = body.getValue("next");
      if (next == null) {
        return new Complete(entries, pages);
      }
      if (!(next instanceof String cursor) || cursor.isEmpty() || cursor.equals(after)) {
        return new Incomplete(page + " answered a next cursor that does not move on");
      }
      after = cursor;
    }
    return new Incomplete(url + " did not end within " + MAX_PAGES + " pages");
  }

  private HttpResponse<String> send(String url) throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + bearer.token())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /** The upstream's own {@code message}, when its body carries one, for the log line. */
  private static String message(String body) {
    try {
      if (new JsonObject(body).getValue("message") instanceof String message && !message.isBlank()) {
        String line = message.strip();
        return ": " + (line.length() > 200 ? line.substring(0, 200) + "…" : line);
      }
    } catch (RuntimeException notJson) {
      // A status alone says enough.
    }
    return "";
  }
}
