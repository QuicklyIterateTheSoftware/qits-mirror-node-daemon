package eu.wohlben.qits.mirrornode.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The pin resolves, to a CalVer, under the coordinates the release pushes.
 *
 * <p>It asserts the <em>shape</em> of the version, not a value: the version is whatever release
 * stamped this tree, so a literal would be a line every release has to edit.
 */
class MirrorNodeImageTest {

  @Test
  void theVersionIsFilteredInAndIsACalVer() {
    String version = MirrorNodeImage.VERSION;
    assertTrue(
        version.matches("[0-9][0-9.]*[0-9]"),
        () -> "not a CalVer — is resource filtering still on? got: " + version);
  }

  @Test
  void theRepositoryIsTheOneTheReleasePushes() {
    // A cross-repository contract: release.yml's `type: docker` artifact and the buildctl push tag
    // say `qits/qits-mirror-node`, and qits-system composes the ack's image from this constant.
    assertEquals("qits/qits-mirror-node", MirrorNodeImage.REPOSITORY);
    assertEquals(
        "registry.qits.example.eu/qits/qits-mirror-node:" + MirrorNodeImage.VERSION,
        MirrorNodeImage.reference("registry.qits.example.eu"));
  }
}
