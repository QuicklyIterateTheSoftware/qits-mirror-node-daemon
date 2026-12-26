package eu.wohlben.qits.mirrornode;

import static eu.wohlben.qits.mirrornode.ArtifactPaths.Kind.CACHE;
import static eu.wohlben.qits.mirrornode.ArtifactPaths.Kind.FORWARD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

class ArtifactPathsTest {

  private static final String M = "/artifacts/maven/maven/eu/wohlben/qits/demo";
  private static final String C = "/artifacts/maven/central/org/apache/commons/commons-lang3";

  @Test
  void mavenReleaseFilesAndTheirChecksumsAndSignaturesAreCached() {
    for (String path :
        List.of(
            M + "/1.2.3/demo-1.2.3.jar",
            M + "/1.2.3/demo-1.2.3.pom",
            M + "/1.2.3/demo-1.2.3-sources.jar",
            M + "/1.2.3/demo-1.2.3.jar.sha1",
            M + "/1.2.3/demo-1.2.3.jar.md5",
            M + "/1.2.3/demo-1.2.3.pom.sha256",
            M + "/1.2.3/demo-1.2.3.pom.sha512",
            M + "/1.2.3/demo-1.2.3.jar.asc",
            M + "/2026.1206.114529/demo-2026.1206.114529.module",
            C + "/3.17.0/commons-lang3-3.17.0.jar")) {
      assertEquals(CACHE, ArtifactPaths.classify(path, false), path);
    }
  }

  @Test
  void timestampedSnapshotFilesAreCachedButLiteralSnapshotsAndMetadataAreForwarded() {
    assertEquals(CACHE, ArtifactPaths.classify(M + "/1.0-SNAPSHOT/demo-1.0-20261206.114529-3.jar", false));
    assertEquals(
        CACHE, ArtifactPaths.classify(M + "/1.0-SNAPSHOT/demo-1.0-20261206.114529-3-tests.jar.sha1", false));
    for (String path :
        List.of(
            M + "/1.0-SNAPSHOT/demo-1.0-SNAPSHOT.jar",
            M + "/1.0-SNAPSHOT/demo-1.0-SNAPSHOT.pom.sha1",
            M + "/1.0-SNAPSHOT/maven-metadata.xml",
            M + "/1.0-SNAPSHOT/other-1.0-20261206.114529-3.jar",
            M + "/maven-metadata.xml",
            M + "/maven-metadata.xml.sha1",
            M + "/maven-metadata.xml.md5",
            M + "/maven-metadata.xml.sha256")) {
      assertEquals(FORWARD, ArtifactPaths.classify(path, false), path);
    }
  }

  @Test
  void npmTarballsAreCachedAndPackumentsForwarded() {
    assertEquals(
        CACHE, ArtifactPaths.classify("/artifacts/npm/npmjs/lodash/-/lodash-4.17.21.tgz", false));
    assertEquals(
        CACHE, ArtifactPaths.classify("/artifacts/npm/npm/@qits/angular/-/angular-1.0.0.tgz", false));
    assertEquals(FORWARD, ArtifactPaths.classify("/artifacts/npm/npmjs/lodash", false));
    assertEquals(FORWARD, ArtifactPaths.classify("/artifacts/npm/npm/@qits%2fangular", false));
    assertEquals(FORWARD, ArtifactPaths.classify("/artifacts/npm/npm/@qits/angular", false));
  }

  @Test
  void goModuleVersionFilesAreCachedAndListLatestAndSumdbForwarded() {
    String mod = "/artifacts/go/golang/github.com/!burnt!sushi/toml";
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v1.4.0.info", false));
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v1.4.0.mod", false));
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v1.4.0.zip", false));
    assertEquals(FORWARD, ArtifactPaths.classify(mod + "/@v/list", false));
    assertEquals(FORWARD, ArtifactPaths.classify(mod + "/@latest", false));
    // qits-3308: canonical versions only, as the go command escapes them.
    String qits = "/artifacts/go/go/qits.wohlben.eu/qits-integrations-golib/@v/";
    assertEquals(CACHE, ArtifactPaths.classify(qits + "v0.20261204.81632.zip", false));
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v0.0.0-20231010123456-abcdef012345.mod", false));
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v2.0.0+incompatible.info", false));
    assertEquals(CACHE, ArtifactPaths.classify(mod + "/@v/v1.0.0-!r!c.1.zip", false));
    // A query moves: a branch, a moving tag, a commit prefix, a non-canonical version.
    for (String query :
        java.util.List.of("master", "main", "abcdef0", "v1.4", "v1", "v01.2.3", "V1.2.3", "latest")) {
      assertEquals(FORWARD, ArtifactPaths.classify(mod + "/@v/" + query + ".info", false), query);
    }
    assertEquals(FORWARD, ArtifactPaths.classify(mod + "/@v/v1.4.0.txt", false));
    assertEquals(
        FORWARD, ArtifactPaths.classify("/artifacts/go/golang/sumdb/sum.golang.org/supported", false));
    assertEquals(
        FORWARD,
        ArtifactPaths.classify("/artifacts/go/golang/sumdb/sum.golang.org/lookup/x@v1.0.0", false));
  }

  @Test
  void anythingUnclassifiedQueriedOrHiddenIsForwarded() {
    assertEquals(FORWARD, ArtifactPaths.classify(M + "/1.2.3/demo-1.2.3.jar", true));
    assertEquals(FORWARD, ArtifactPaths.classify("/artifacts/go/go/index.html", false));
    assertEquals(FORWARD, ArtifactPaths.classify(M + "/1.2.3/.demo-1.2.3.jar.qits-tmp-x", false));
    assertEquals(FORWARD, ArtifactPaths.classify(M + "/1.2.3/README", false));
    assertEquals(FORWARD, ArtifactPaths.classify("/a.jar", false));
  }

  @Test
  void onlyTheBlobsOfTheBaselinesRepositoryAreCached() {
    String list = "/artifacts/api/repositories/ci-baselines/blobs";
    String id = "0123456789abcdef".repeat(4);
    assertEquals(CACHE, ArtifactPaths.classify(list + "/" + id, false));
    assertEquals(FORWARD, ArtifactPaths.classify(list + "/" + id, true));
    for (String path :
        List.of(
            list,
            list + "/" + id.substring(1),
            list + "/" + id + "0",
            list + "/" + id.toUpperCase(java.util.Locale.ROOT),
            list + "/g" + id.substring(1),
            list + "/%30" + id.substring(1),
            list + "/" + id + "/x",
            list + "/" + id + "\n",
            "/x" + list + "/" + id,
            "/artifacts/api/repositories/ci-screenshots/blobs/" + id,
            "/artifacts/api/repositories/ci-baselines-2/blobs/" + id,
            "/artifacts/api/repositories/ci-baselines/files/" + id,
            "/artifacts/api/inventory/files")) {
      assertEquals(FORWARD, ArtifactPaths.classify(path, false), path);
    }
  }

  @Test
  void traversalAbsolutePathsAndEncodedSlashesAreRefused() {
    for (String path :
        List.of(
            "",
            "/",
            "/a/../b.jar",
            "/a/./b.jar",
            "/..",
            "/a/%2e%2e/b",
            "/a/%2E./b",
            "//etc/passwd",
            "/a//b",
            "/a%2Fb/c.jar",
            "/a%2fb",
            "/a\\b",
            "/a%5cb",
            "/a%00b",
            "/@scope%2f..")) {
      assertNotNull(ArtifactPaths.refusal(path), path);
    }
    assertNull(ArtifactPaths.refusal(M + "/1.2.3/demo-1.2.3.jar"));
    assertNull(ArtifactPaths.refusal("/artifacts/pypi/pypi/simple/requests/"));
    assertNotNull(ArtifactPaths.refusal("/artifacts/pypi/pypi/simple/requests//"));
    assertNotNull(ArtifactPaths.refusal("/artifacts/pypi/pypi/simple/../"));
    assertNotNull(ArtifactPaths.refusal(M + "/"));
    assertNull(ArtifactPaths.refusal("/artifacts/npm/npm/@qits%2fangular"));
    assertNull(ArtifactPaths.refusal("/artifacts/npm/npm/@qits%2Fangular"));
    assertNull(ArtifactPaths.refusal("/artifacts/go/golang/github.com/!burnt!sushi/toml/@v/list"));
  }

  @Test
  void aPackumentsTarballUrlsOnAnUpstreamOriginPointAtTheMirror() {
    PackumentRewriter rewriter =
        new PackumentRewriter(
            java.util.Map.of(
                "https://registry.qits.example.org", "http://10.0.0.1:47380/artifacts/registry"));
    String body =
        "{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\"https://registry.qits.example.org/artifacts/npm/npm/@qits/a/-/a-1.0.0.tgz\"}},"
            + "\"2.0.0\":{\"dist\":{\"tarball\" : \"https://registry.qits.example.org/artifacts/npm/npmjs/a/-/a-2.0.0.tgz\",\"shasum\":\"ü\"}},"
            + "\"3.0.0\":{\"dist\":{\"tarball\":\"https://elsewhere.example.org/a-3.0.0.tgz\"}}},"
            + "\"homepage\":\"https://registry.qits.example.org/\"}";
    String rewritten =
        new String(
            rewriter.rewrite(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(
        body.replace(
            "https://registry.qits.example.org/artifacts/npm",
            "http://10.0.0.1:47380/artifacts/registry/artifacts/npm"),
        rewritten);
  }

  // --- qits-3357: hosted Go lookups outside the platform's module prefix ----------------------------

  private static final String P = "qits.example.org";
  private static final String H = "/artifacts/go/go/";
  private static final List<String> FORMS =
      List.of(
          "/@v/list",
          "/@latest",
          "/@v/v1.2.3.info",
          "/@v/v1.2.3.mod",
          "/@v/v1.2.3.zip",
          "/@v/v0.0.0-20261204081632-abcdef123456.zip",
          "/@v/main.info");

  @Test
  void everyModuleFormOfAThirdPartyModuleOnTheHostedPathIsForeign() {
    for (String form : FORMS) {
      assertEquals("example.com/lib", ArtifactPaths.foreignGoModule(H + "example.com/lib" + form, P), form);
      assertEquals(
          "github.com/BurntSushi/toml",
          ArtifactPaths.foreignGoModule(H + "github.com/!burnt!sushi/toml" + form, P),
          "escaped: " + form);
      assertNull(
          ArtifactPaths.foreignGoModule("/artifacts/go/golang/golang.org/x/text" + form, P),
          "go proxy forwards external modules: " + form);
    }
  }

  @Test
  void aModuleUnderThePlatformPrefixIsNotForeign() {
    for (String form : FORMS) {
      assertNull(ArtifactPaths.foreignGoModule(H + P + "/qits-integrations-golib" + form, P), form);
      assertNull(ArtifactPaths.foreignGoModule(H + P + "/!demo/v2" + form, P), "escaped: " + form);
      assertNull(ArtifactPaths.foreignGoModule(H + P + form, P), "the prefix itself: " + form);
      assertNull(ArtifactPaths.foreignGoModule(H + P + "/x" + form, P + "/"), "a trailing slash: " + form);
    }
  }

  @Test
  void thePrefixMatchesWholeElementsOnly() {
    assertEquals(P + "x/demo", ArtifactPaths.foreignGoModule(H + P + "x/demo/@v/list", P));
    assertEquals(P + ".evil.com/demo", ArtifactPaths.foreignGoModule(H + P + ".evil.com/demo/@latest", P));
    assertEquals("Qits.example.org/demo", ArtifactPaths.foreignGoModule(H + "!qits.example.org/demo/@latest", P));
    assertEquals("example.org/qits.example.org", ArtifactPaths.foreignGoModule(H + "example.org/" + P + "/@latest", P));
  }

  @Test
  void whatIsNotAHostedModuleLookupIsLeftAlone() {
    for (String path :
        List.of(
            "/artifacts/maven/maven/example/lib/1.0/lib-1.0.jar",
            "/artifacts/go/golang/github.com/cenkalti/backoff/v5/@v/v5.0.3.mod",
            "/artifacts/npm/npm/lodash",
            H + "sumdb/sum.golang.org/supported",
            H + "sumdb/sum.golang.org/lookup/example.com/lib@v1.0.0",
            H + "example.com/lib",
            H + "example.com/lib/@v",
            H + "example.com/lib/@v/",
            H + "example.com/lib/@v/list/extra",
            H + "@latest",
            H + "@v/list",
            H + "example.com/Lib/@v/list",
            H + "example.com/lib!/@v/list",
            H + "example.com/li!Ab/@v/list",
            H + "example.com/%6cib/@v/list")) {
      assertNull(ArtifactPaths.foreignGoModule(path, P), path);
    }
  }

  @Test
  void withoutAPrefixNothingIsForeign() {
    for (String form : FORMS) {
      assertNull(ArtifactPaths.foreignGoModule(H + "example.com/lib" + form, null), form);
    }
  }
}
