package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Forks the {@code git} CLI, as qits-ci-daemon's {@code CommandRunner} does: one argv, an
 * environment built from scratch, a wall-clock bound, and the last few kilobytes of the merged
 * output kept for the one line a failure is logged with.
 *
 * <p><b>The environment is the runner's, never the daemon's.</b> The daemon's own environment holds
 * the client secret; a git child gets {@link #baseEnvironment} plus what each call adds (the bearer,
 * scoped to githost, for a network call only). {@code GIT_TERMINAL_PROMPT=0} so a 401 is a failure
 * rather than a prompt nobody answers, and the low-speed pair qits-workspace-daemon's {@code
 * Provisioner} settled on (qits-1750, qits-2172): below 1000 B/s for 300 s straight libcurl abandons
 * the transfer, which bounds a stall without killing a large clone that keeps moving — githost spends
 * about a minute preparing a big pack before its first byte.
 */
final class GitRunner {

  /** The tail of the output a failure is reported with. */
  static final int OUTPUT_TAIL = 4096;

  /** What one invocation came to. {@code exitCode} is {@code -1} for a timeout or a failed fork. */
  record Result(int exitCode, String output, Duration took) {
    boolean ok() {
      return exitCode == 0;
    }

    /** The output's last line, for a log line that says why. */
    String lastLine() {
      String trimmed = output.strip();
      int cut = trimmed.lastIndexOf('\n');
      return cut < 0 ? trimmed : trimmed.substring(cut + 1);
    }
  }

  private final String git;
  private final Map<String, String> baseEnvironment;
  private final Duration timeout;

  GitRunner(String git, Map<String, String> baseEnvironment, Duration timeout) {
    this.git = git;
    this.baseEnvironment = Map.copyOf(baseEnvironment);
    this.timeout = timeout;
  }

  /**
   * The environment every git child of the binary starts from: {@code PATH} and {@link #INHERITED}
   * of the daemon's own, and the three fixed settings above. Nothing else is inherited.
   */
  static Map<String, String> daemonEnvironment(Map<String, String> processEnv) {
    Map<String, String> env = new HashMap<>();
    env.put("PATH", processEnv.getOrDefault("PATH", "/usr/local/bin:/usr/bin:/bin"));
    for (String name : INHERITED) {
      String value = processEnv.get(name);
      if (value != null) {
        env.put(name, value);
      }
    }
    env.putAll(fixed());
    return env;
  }

  /**
   * What a git child may still see of the daemon's environment: where it lives, and how a node that
   * reaches the platform through a proxy or a private CA says so — never a credential.
   */
  static final List<String> INHERITED =
      List.of(
          "HOME",
          "http_proxy",
          "https_proxy",
          "no_proxy",
          "HTTP_PROXY",
          "HTTPS_PROXY",
          "NO_PROXY",
          "SSL_CERT_FILE",
          "SSL_CERT_DIR",
          "GIT_SSL_CAINFO");

  /** The settings no git child here runs without. */
  static Map<String, String> fixed() {
    return Map.of(
        "GIT_TERMINAL_PROMPT", "0",
        "GIT_HTTP_LOW_SPEED_LIMIT", "1000",
        "GIT_HTTP_LOW_SPEED_TIME", "300");
  }

  String binary() {
    return git;
  }

  Map<String, String> baseEnvironment() {
    return baseEnvironment;
  }

  /**
   * Runs {@code git <args>} in {@code directory} (null: the process's own) with {@code extraEnv} laid
   * over the base environment, and waits for it, at most the runner's timeout.
   */
  Result run(List<String> args, Map<String, String> extraEnv, Path directory)
      throws InterruptedException {
    List<String> argv = new ArrayList<>(args.size() + 1);
    argv.add(git);
    argv.addAll(args);
    ProcessBuilder builder = new ProcessBuilder(argv).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().putAll(baseEnvironment);
    builder.environment().putAll(extraEnv);
    if (directory != null) {
      builder.directory(directory.toFile());
    }
    long started = System.nanoTime();
    Process process;
    try {
      process = builder.start();
    } catch (IOException e) {
      return new Result(-1, "cannot start git: " + e.getMessage(), since(started));
    }
    try {
      // No git call here reads stdin; an open pipe would only let one wait on it.
      process.getOutputStream().close();
    } catch (IOException ignored) {
      // Already closed.
    }
    Tail tail = new Tail(process.getInputStream());
    Thread pump = Thread.ofPlatform().daemon().name("qits-mirror-node-git-output").start(tail);
    boolean exited;
    try {
      exited = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      process.destroyForcibly();
      throw interrupted;
    }
    if (!exited) {
      process.destroyForcibly();
      process.waitFor(10, TimeUnit.SECONDS);
      pump.join(1000);
      return new Result(
          -1, tail.text() + "\ngit ran past its " + timeout.toSeconds() + " s bound", since(started));
    }
    pump.join(5000);
    return new Result(process.exitValue(), tail.text(), since(started));
  }

  private static Duration since(long startedNanos) {
    return Duration.ofNanos(System.nanoTime() - startedNanos);
  }

  /** Drains a child's output, keeping only its last {@link #OUTPUT_TAIL} bytes. */
  private static final class Tail implements Runnable {
    private final InputStream in;
    private final byte[] ring = new byte[OUTPUT_TAIL];
    private long total;

    Tail(InputStream in) {
      this.in = in;
    }

    @Override
    public void run() {
      byte[] buffer = new byte[8192];
      try (in) {
        int read;
        while ((read = in.read(buffer)) >= 0) {
          synchronized (this) {
            for (int i = 0; i < read; i++) {
              ring[(int) (total++ % OUTPUT_TAIL)] = buffer[i];
            }
          }
        }
      } catch (IOException closed) {
        // The child is gone; what was read is what there is.
      }
    }

    synchronized String text() {
      int length = (int) Math.min(total, OUTPUT_TAIL);
      byte[] out = new byte[length];
      long start = total - length;
      for (int i = 0; i < length; i++) {
        out[i] = ring[(int) ((start + i) % OUTPUT_TAIL)];
      }
      return new String(out, StandardCharsets.UTF_8);
    }
  }
}
