package eu.wohlben.qits.mirrornode;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The binary's name and version, the version filtered from {@code ${project.version}} at build time
 * (qits-ci-daemon's {@code CiDaemonBinary}, without the jar around it: nothing pins this version but
 * the image tag). The release's QA step runs {@code --version} on the built binary and holds it to
 * the tree's pom, so a refused value here is a red gate, never a shipped image.
 */
public final class MirrorNodeBinary {

  private static final String RESOURCE = "mirror-node-binary.properties";

  /** The binary's file name, and the image's name under {@code qits/}. */
  public static final String NAME = "qits-mirror-node";

  public static final String VERSION = readVersion();

  private static String readVersion() {
    Properties p = new Properties();
    try (InputStream in = MirrorNodeBinary.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException(
            RESOURCE + " is not on the classpath beside " + MirrorNodeBinary.class.getName());
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("cannot read " + RESOURCE, e);
    }
    String version = p.getProperty("version", "");
    if (version.isBlank() || version.startsWith("$")) {
      // `$` is resource filtering switched off: the literal `${project.version}` would be printed.
      throw new IllegalStateException(RESOURCE + " carries no resolved version: '" + version + "'");
    }
    return version;
  }

  private MirrorNodeBinary() {}
}
