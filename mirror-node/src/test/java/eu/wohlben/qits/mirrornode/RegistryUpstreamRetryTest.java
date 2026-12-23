package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link RegistryUpstream}'s retry schedule on a clock the sleeper moves, against a loopback port
 * nobody listens on: every attempt is a fast {@link ConnectException}, and no test waits for real.
 */
class RegistryUpstreamRetryTest {

  private final AtomicLong now = new AtomicLong(1_000_000);
  private final List<Long> sleeps = new ArrayList<>();
  private final HttpClient http =
      HttpClient.newBuilder()
          .proxy(HttpClient.Builder.NO_PROXY)
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @Test
  void aConnectionFailureIsRetriedWithADoublingBackoffUntilTheBudgetAndThenThrown()
      throws Exception {
    RegistryUpstream upstream =
        new RegistryUpstream(
            http,
            "client",
            "secret",
            now::get,
            millis -> {
              sleeps.add(millis);
              now.addAndGet(millis);
            },
            RegistryUpstream.RETRY_BUDGET);
    assertThrows(
        ConnectException.class,
        () -> upstream.send("GET", URI.create(closed() + "/v2/qits/app/manifests/1"), Map.of()));
    // Capped at 5 s, the last wait cut to what is left of the 30 s; no attempt after it is spent.
    assertEquals(List.of(500L, 1000L, 2000L, 4000L, 5000L, 5000L, 5000L, 5000L, 2500L), sleeps);
  }

  @Test
  void anInterruptedWaitEndsTheRetriesUnchanged() throws Exception {
    InterruptedException interrupted = new InterruptedException("stopping");
    RegistryUpstream upstream =
        new RegistryUpstream(
            http,
            "client",
            "secret",
            now::get,
            millis -> {
              throw interrupted;
            },
            RegistryUpstream.RETRY_BUDGET);
    InterruptedException thrown =
        assertThrows(
            InterruptedException.class,
            () -> upstream.send("GET", URI.create(closed() + "/v2/qits/app/blobs/x"), Map.of()));
    assertEquals(interrupted, thrown);
  }

  @Test
  void onlyWhatTheNextAttemptMaySeeDifferentlyIsTransient() {
    assertEquals(
        List.of(502, 503, 504),
        List.of(400, 401, 403, 404, 429, 500, 501, 502, 503, 504, 505).stream()
            .filter(RegistryUpstream::isTransient)
            .toList());
  }

  private static String closed() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return "http://127.0.0.1:" + socket.getLocalPort();
    }
  }
}
