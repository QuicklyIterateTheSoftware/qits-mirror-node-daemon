package eu.wohlben.qits.mirrornode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * Follows qits-events' live stream of githost pushes and repository lifecycle events ({@code GET
 * <eventsUrl>/events/api/stream?names=} {@link RepoEvent#NAMES_QUERY}: {@code SCMPublishCommit,
 * SCMPublishTag, SCMDeleteBranch, SCMDeleteTag, RepositoryArchived, RepositoryUnarchived,
 * RepositoryRenamed, RepositoryDeleted}) and hands every frame to the {@link Listener}.
 *
 * <p><b>qits checkout-daemon's {@code ReleaseWatcher} loop, ported.</b> The same mechanics: a drop
 * or a refusal is followed by a reconnect after 1, 2, 4 … up to 30 seconds, reset on a connect; a
 * stream silent for {@link #IDLE_LIMIT} (three of the service's 20-second keepalives) counts as
 * dropped, because a TCP connection can stay open on this side after the other has gone; stopping
 * aborts the connection, never the thread.
 *
 * <p><b>Two differences, both because this is a daemon and not a command.</b> Nothing ends the loop
 * but {@link #stop()}: a 4xx is retried at the same backoff instead of being the command's exit code
 * — a 401 drops the cached token first, since a revoked or rotated one is the likely cause — so a
 * mirror whose credential is briefly refused recovers without the runner restarting it. And the
 * listener hears {@link Listener#connected()} on every connect, because the stream never replays: a
 * push made while it was down is only ever caught by the full fetch that answers it.
 */
final class EventFollower implements Runnable {

  private static final Logger LOG = Logger.getLogger(EventFollower.class);

  /** Three keepalives missed. */
  static final Duration IDLE_LIMIT = Duration.ofSeconds(60);

  static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
  static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

  /** What the stream's life means to the mirror. Called on the follower's thread. */
  interface Listener {
    /** The stream answered 200: from here on, nothing pushed is missed. */
    void connected();

    /** The stream ended, dropped or was refused. */
    void disconnected();

    /** One frame's {@code data:}. */
    void frame(String data);
  }

  private final HttpClient http;
  private final URI stream;
  private final TokenSource bearer;
  private final Listener listener;
  private final Duration idleLimit;
  private final Duration firstBackoff;
  private final Duration maxBackoff;

  private final Object sleeper = new Object();
  private volatile boolean stopRequested;
  private volatile InputStream current;

  EventFollower(
      HttpClient http,
      String eventsUrl,
      TokenSource bearer,
      Listener listener,
      Duration idleLimit,
      Duration firstBackoff,
      Duration maxBackoff) {
    this.http = http;
    this.stream = URI.create(eventsUrl + "/events/api/stream?names=" + RepoEvent.NAMES_QUERY);
    this.bearer = bearer;
    this.listener = listener;
    this.idleLimit = idleLimit;
    this.firstBackoff = firstBackoff;
    this.maxBackoff = maxBackoff;
  }

  /** Ends the follow from any thread; {@link #run()} then returns. */
  void stop() {
    stopRequested = true;
    synchronized (sleeper) {
      sleeper.notifyAll();
    }
    InputStream open = current;
    if (open != null) {
      closeQuietly(open);
    }
  }

  @Override
  public void run() {
    ScheduledExecutorService watchdog =
        Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("qits-mirror-node-stream-watchdog").unstarted(r));
    try {
      loop(watchdog);
    } finally {
      watchdog.shutdownNow();
    }
  }

  private void loop(ScheduledExecutorService watchdog) {
    Duration backoff = firstBackoff;
    boolean wasConnected = false;
    while (!stopRequested) {
      String trouble;
      try {
        HttpResponse<InputStream> response = open();
        if (response.statusCode() != 200) {
          closeQuietly(response.body());
          if (response.statusCode() == 401) {
            bearer.invalidate();
          }
          trouble = "the stream answered " + response.statusCode();
        } else {
          current = response.body();
          if (stopRequested) {
            closeQuietly(current);
            break;
          }
          LOG.infof("%s %s", wasConnected ? "connected again to" : "connected to", stream);
          wasConnected = true;
          backoff = firstBackoff;
          listener.connected();
          try {
            trouble = read(response.body(), watchdog);
          } finally {
            listener.disconnected();
          }
        }
      } catch (IOException e) {
        trouble = "the stream could not be opened (" + describe(e) + ")";
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      } finally {
        current = null;
      }
      if (stopRequested) {
        break;
      }
      LOG.warnf(
          "%s; reconnecting in %d s%s",
          trouble,
          backoff.toSeconds(),
          wasConnected ? " (every repository is fetched again once it connects)" : "");
      sleep(backoff);
      backoff = backoff.multipliedBy(2).compareTo(maxBackoff) > 0 ? maxBackoff : backoff.multipliedBy(2);
    }
    LOG.info("event stream stopped");
  }

  private HttpResponse<InputStream> open() throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(stream)
            // Bounds the wait for the response head only; the body is bounded by the watchdog.
            .timeout(Duration.ofSeconds(30))
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer " + bearer.token())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofInputStream());
  }

  /** Reads until the stream ends. Answers why it ended, or null for a stop. */
  private String read(InputStream body, ScheduledExecutorService watchdog) {
    SseParser parser = new SseParser();
    AtomicLong lastLine = new AtomicLong(System.nanoTime());
    AtomicBoolean idle = new AtomicBoolean();
    long period = Math.max(TimeUnit.MILLISECONDS.toNanos(50), idleLimit.toNanos() / 4);
    ScheduledFuture<?> watch =
        watchdog.scheduleAtFixedRate(
            () -> {
              if (System.nanoTime() - lastLine.get() > idleLimit.toNanos()
                  && idle.compareAndSet(false, true)) {
                closeQuietly(body);
              }
            },
            period,
            period,
            TimeUnit.NANOSECONDS);
    try (BufferedReader lines =
        new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
      String line;
      while (!stopRequested && (line = lines.readLine()) != null) {
        lastLine.set(System.nanoTime());
        Optional<SseParser.Event> event = parser.accept(line);
        if (event.isPresent()) {
          try {
            listener.frame(event.get().data());
          } catch (RuntimeException bug) {
            LOG.errorf(bug, "a frame could not be handled; the stream carries on");
          }
        }
      }
      return stopRequested ? null : "the stream ended";
    } catch (IOException dropped) {
      if (stopRequested) {
        return null;
      }
      if (idle.get()) {
        return "the stream sent nothing, not even a keepalive, for " + idleLimit.toSeconds() + " s";
      }
      return "the stream dropped (" + describe(dropped) + ")";
    } finally {
      watch.cancel(false);
      closeQuietly(body);
    }
  }

  private void sleep(Duration duration) {
    long deadline = System.nanoTime() + duration.toNanos();
    synchronized (sleeper) {
      while (!stopRequested) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return;
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(sleeper, left);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  private static void closeQuietly(InputStream in) {
    try {
      in.close();
    } catch (IOException ignored) {
      // Closing is how a connection is aborted; a failure to close is nothing more to do.
    }
  }

  private static String describe(Throwable e) {
    String message = e.getMessage();
    return e.getClass().getSimpleName()
        + (message == null || message.isBlank() ? "" : ": " + message);
  }
}
