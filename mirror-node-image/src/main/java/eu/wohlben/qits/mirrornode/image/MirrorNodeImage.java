package eu.wohlben.qits.mirrornode.image;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * <b>What this jar was released with</b>: the {@code qits/qits-mirror-node} image tag of the
 * release that published it (qits-3010).
 *
 * <p>The node mirror is a container the system runner starts on every target whose {@code
 * gitMirror} option is on, from the image qits-system names in its ack. qits-system-service depends
 * on this jar and composes that reference as {@code <registry host>/}{@value #REPOSITORY}{@code
 * :}{@link #VERSION}, so which mirror image runs is a line in its pom: qits-maintenance moves it
 * like any internal pin, and qits-system's own release request gates the move.
 *
 * <p><b>The value is this module's {@code ${project.version}}, resolved at build time</b> into
 * {@code mirror-node-image.properties} beside this class. The release flow stamps the pom with the
 * version it is about to tag, and the same release pushes the image under that tag — before this
 * jar is published — so "the version of this jar" and "the image tag" are one string by
 * construction. A missing, blank or unfiltered value is refused loudly rather than defaulted.
 *
 * <p>Framework-free: a {@code Properties} load off the classpath, because the consumer is a Quarkus
 * service and this reactor's binary is a native image, and they share no framework.
 */
public final class MirrorNodeImage {

  /** The resource the build filters {@code ${project.version}} into, beside this class. */
  private static final String RESOURCE = "mirror-node-image.properties";

  /**
   * The image repository, unqualified: the registry is one service under several addresses, so
   * the reader supplies its own host. The same string this repository's {@code release.yml}
   * declares as its docker artifact and its release step pushes.
   */
  public static final String REPOSITORY = "qits/qits-mirror-node";

  /** The released version: the tag of the image published beside this jar. */
  public static final String VERSION = readVersion();

  private static String readVersion() {
    Properties p = new Properties();
    try (InputStream in = MirrorNodeImage.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException(
            RESOURCE + " is not on the classpath beside " + MirrorNodeImage.class.getName());
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("cannot read " + RESOURCE, e);
    }
    String version = p.getProperty("version", "");
    if (version.isBlank() || version.startsWith("$")) {
      // `$` is resource filtering switched off: the literal `${project.version}` would become an
      // image tag nothing can pull.
      throw new IllegalStateException(RESOURCE + " carries no resolved version: '" + version + "'");
    }
    return version;
  }

  /** {@code <registryHost>/qits/qits-mirror-node:<VERSION>}, the full reference to pull. */
  public static String reference(String registryHost) {
    return registryHost + "/" + REPOSITORY + ":" + VERSION;
  }

  private MirrorNodeImage() {}
}
