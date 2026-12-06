package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MirrorNodeSettingsTest {

  static Map<String, String> runnerEnvironment() {
    Map<String, String> env = new HashMap<>();
    env.put("QITS_MIRROR_NODE_CLIENT_ID", "node-mirror-abc");
    env.put("QITS_MIRROR_NODE_CLIENT_SECRET", "s3cret");
    env.put("QITS_MIRROR_NODE_TOKEN_URL", "https://idp.qits.example.org/idp/token");
    env.put("QITS_MIRROR_NODE_GITHOST_URL", "https://githost.qits.example.org/git/");
    env.put("QITS_MIRROR_NODE_EVENTS_URL", "https://events.qits.example.org");
    env.put("QITS_MIRROR_NODE_PROJECTS_URL", "https://projects.qits.example.org");
    env.put("QITS_MIRROR_NODE_DATA_DIR", "/var/lib/qits-mirror-node");
    env.put("QITS_MIRROR_NODE_BIND_ADDRESS", "172.30.0.1");
    env.put("QITS_MIRROR_NODE_PORT", "47380");
    return env;
  }

  @Test
  void theRunnersEnvironmentIsReadAsItIsHandedOver() throws Exception {
    MirrorNodeSettings settings = MirrorNodeSettings.parse(runnerEnvironment()::get);
    assertEquals("https://githost.qits.example.org/git", settings.githostUrl(), "no trailing slash");
    assertEquals(Path.of("/var/lib/qits-mirror-node"), settings.dataDir());
    assertEquals("172.30.0.1", settings.bindAddress());
    assertEquals(47380, settings.port());
    assertEquals("qits-platform", settings.audience());
    assertEquals(2, settings.syncParallelism());
    assertFalse(settings.toString().contains("s3cret"), "the secret is never in a log line");
  }

  @Test
  void aMissingVariableIsNamedAndEveryOneOfThemAtOnce() {
    Map<String, String> env = runnerEnvironment();
    env.remove("QITS_MIRROR_NODE_CLIENT_SECRET");
    env.put("QITS_MIRROR_NODE_EVENTS_URL", "  ");
    var refused = assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(env::get));
    assertTrue(refused.getMessage().contains("QITS_MIRROR_NODE_CLIENT_SECRET"), refused.getMessage());
    assertTrue(refused.getMessage().contains("QITS_MIRROR_NODE_EVENTS_URL"), refused.getMessage());
  }

  @Test
  void anEmptyEnvironmentRefusesTheStartWithExitTwo() throws Exception {
    assertEquals(MirrorNodeSettings.MISCONFIGURED, Main.run(null, name -> null, false));
  }

  @Test
  void unsetBindAddressAndPortMeanEveryInterfaceOn8080() throws Exception {
    Map<String, String> env = runnerEnvironment();
    env.remove("QITS_MIRROR_NODE_BIND_ADDRESS");
    env.remove("QITS_MIRROR_NODE_PORT");
    MirrorNodeSettings settings = MirrorNodeSettings.parse(env::get);
    assertEquals("0.0.0.0", settings.bindAddress());
    assertEquals(8080, settings.port());
  }

  @Test
  void theProbeAsksTheBindAddressOrTheLoopback() {
    assertEquals("127.0.0.1", MirrorNodeSettings.probeHost("0.0.0.0"));
    assertEquals("172.30.0.1", MirrorNodeSettings.probeHost("172.30.0.1"));
    assertEquals("[::1]", MirrorNodeSettings.probeHost("::"));
    assertEquals("[fd00::1]", MirrorNodeSettings.probeHost("fd00::1"));
  }

  @Test
  void aBadBindAddressOrPortRefusesTheStart() {
    for (var bad : Map.of("QITS_MIRROR_NODE_BIND_ADDRESS", "gateway", "QITS_MIRROR_NODE_PORT", "70000").entrySet()) {
      Map<String, String> env = runnerEnvironment();
      env.put(bad.getKey(), bad.getValue());
      assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(env::get), bad.getKey());
    }
  }

  static Map<String, String> imagesOnlyEnvironment() {
    Map<String, String> env = new HashMap<>();
    env.put("QITS_MIRROR_NODE_GIT", "false");
    env.put("QITS_MIRROR_NODE_IMAGES", "true");
    env.put("QITS_MIRROR_NODE_CLIENT_ID", "node-mirror-abc");
    env.put("QITS_MIRROR_NODE_CLIENT_SECRET", "s3cret");
    env.put("QITS_MIRROR_NODE_TOKEN_URL", "https://idp.qits.example.org/idp/token");
    env.put("QITS_MIRROR_NODE_REGISTRY_URL", "https://registry.qits.example.org/");
    env.put("QITS_MIRROR_NODE_IMAGE_MIRROR_URL", "https://mirror.qits.example.org");
    return env;
  }

  @Test
  void anImagesOnlyMirrorNeedsNoGithostEventsOrProjectsVariables() throws Exception {
    MirrorNodeSettings settings = MirrorNodeSettings.parse(imagesOnlyEnvironment()::get);
    assertFalse(settings.git());
    assertTrue(settings.images());
    assertEquals(null, settings.githostUrl());
    assertEquals("https://registry.qits.example.org", settings.registryUrl(), "no trailing slash");
    assertEquals("https://mirror.qits.example.org", settings.imageMirrorUrl());
    assertEquals("0.0.0.0", settings.imagesBindAddress());
    assertEquals(47381, settings.imagesPort());
    assertEquals(Path.of("/var/lib/qits-mirror-node-images"), settings.imagesDir());
    assertEquals(21474836480L, settings.imagesMaxBytes());
    assertFalse(settings.toString().contains("s3cret"), "the secret is never in a log line");
  }

  @Test
  void bothKindsReadEveryVariableOfBoth() throws Exception {
    Map<String, String> env = runnerEnvironment();
    env.put("QITS_MIRROR_NODE_IMAGES", "TRUE");
    env.put("QITS_MIRROR_NODE_REGISTRY_URL", "https://registry.qits.example.org");
    env.put("QITS_MIRROR_NODE_IMAGE_MIRROR_URL", "https://mirror.qits.example.org");
    env.put("QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS", "172.31.0.1");
    env.put("QITS_MIRROR_NODE_IMAGES_PORT", "47381");
    env.put("QITS_MIRROR_NODE_IMAGES_DIR", "/srv/images");
    env.put("QITS_MIRROR_NODE_IMAGES_MAX_BYTES", "1048576");
    MirrorNodeSettings settings = MirrorNodeSettings.parse(env::get);
    assertTrue(settings.git(), "git stays on by default");
    assertTrue(settings.images());
    assertEquals("https://githost.qits.example.org/git", settings.githostUrl());
    assertEquals("172.31.0.1", settings.imagesBindAddress());
    assertEquals(Path.of("/srv/images"), settings.imagesDir());
    assertEquals(1048576L, settings.imagesMaxBytes());

    // Both on still needs git's variables.
    env.remove("QITS_MIRROR_NODE_GITHOST_URL");
    var refused = assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(env::get));
    assertTrue(refused.getMessage().contains("QITS_MIRROR_NODE_GITHOST_URL"), refused.getMessage());
  }

  @Test
  void aRunnerFromBeforeTheImagesKindStartsAGitOnlyMirror() throws Exception {
    MirrorNodeSettings settings = MirrorNodeSettings.parse(runnerEnvironment()::get);
    assertTrue(settings.git());
    assertFalse(settings.images());
    assertEquals(null, settings.registryUrl());
  }

  @Test
  void neitherKindRefusesTheStartWithExitTwo() throws Exception {
    Map<String, String> env = runnerEnvironment();
    env.put("QITS_MIRROR_NODE_GIT", "false");
    var refused = assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(env::get));
    assertTrue(refused.getMessage().contains("nothing to serve"), refused.getMessage());
    assertEquals(MirrorNodeSettings.MISCONFIGURED, Main.run(null, env::get, false));
  }

  @Test
  void imagesWithoutTheRegistryUrlRefusesTheStartWithExitTwo() throws Exception {
    Map<String, String> env = imagesOnlyEnvironment();
    env.remove("QITS_MIRROR_NODE_REGISTRY_URL");
    var refused = assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(env::get));
    assertTrue(refused.getMessage().contains("QITS_MIRROR_NODE_REGISTRY_URL"), refused.getMessage());
    assertEquals(MirrorNodeSettings.MISCONFIGURED, Main.run(null, env::get, false));
  }

  @Test
  void aBadSwitchOrACollidingPortRefusesTheStart() {
    Map<String, String> bad = imagesOnlyEnvironment();
    bad.put("QITS_MIRROR_NODE_IMAGES", "yes");
    assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(bad::get));

    Map<String, String> colliding = runnerEnvironment();
    colliding.putAll(imagesOnlyEnvironment());
    colliding.put("QITS_MIRROR_NODE_GIT", "true");
    colliding.put("QITS_MIRROR_NODE_IMAGES_PORT", "47380");
    assertThrows(MirrorNodeSettings.Invalid.class, () -> MirrorNodeSettings.parse(colliding::get));
  }
}
