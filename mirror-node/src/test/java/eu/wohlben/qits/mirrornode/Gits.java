package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The suite's own git: hermetic (no system, global or workspace config) and with a fixed identity. */
final class Gits {

  record Run(int exitCode, String stdout, String stderr) {
    Run ok() {
      if (exitCode != 0) {
        throw new AssertionError("git exited " + exitCode + ": " + stderr + stdout);
      }
      return this;
    }
  }

  private Gits() {}

  /** An environment no developer's or workspace's git configuration reaches. */
  static Map<String, String> environment(Path home) {
    Map<String, String> env = new HashMap<>();
    env.put("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
    env.put("HOME", home.toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_CONFIG_GLOBAL", "/dev/null");
    env.put("GIT_TERMINAL_PROMPT", "0");
    env.put("GIT_AUTHOR_NAME", "suite");
    env.put("GIT_AUTHOR_EMAIL", "suite@example.invalid");
    env.put("GIT_COMMITTER_NAME", "suite");
    env.put("GIT_COMMITTER_EMAIL", "suite@example.invalid");
    return env;
  }

  static Run git(Path home, Path cwd, Map<String, String> extra, String... args)
      throws IOException, InterruptedException {
    List<String> argv = new ArrayList<>();
    argv.add("git");
    argv.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(argv);
    builder.environment().clear();
    builder.environment().putAll(environment(home));
    builder.environment().putAll(extra);
    if (cwd != null) {
      builder.directory(cwd.toFile());
    }
    Process process = builder.start();
    process.getOutputStream().close();
    var out = new java.io.ByteArrayOutputStream();
    var err = new java.io.ByteArrayOutputStream();
    Thread errPump =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    process.getErrorStream().transferTo(err);
                  } catch (IOException ignored) {
                    // gone
                  }
                });
    process.getInputStream().transferTo(out);
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("git " + String.join(" ", args) + " ran past 60 s");
    }
    errPump.join();
    return new Run(
        process.exitValue(),
        out.toString(StandardCharsets.UTF_8),
        err.toString(StandardCharsets.UTF_8));
  }

  static Run git(Path home, Path cwd, String... args) throws IOException, InterruptedException {
    return git(home, cwd, Map.of(), args);
  }
}
