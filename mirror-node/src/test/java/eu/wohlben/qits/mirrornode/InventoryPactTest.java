package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>What the inventory sync asks its upstreams, and why</b> (qits-3020): {@link InventorySync}
 * reads, at start and on its interval, every page of
 *
 * <ul>
 *   <li>qits-artifacts' {@code listInventoryFiles} ({@code GET /artifacts/api/inventory/files}) for
 *       {@code paths[]} and {@code next}, to drop registry-part files the GC removed;
 *   <li>qits-artifacts' {@code listInventoryDigests} ({@code GET /artifacts/api/inventory/digests})
 *       and qits-mirror's ({@code GET /mirror/api/inventory/digests}) for {@code digests[]} and
 *       {@code next}, to drop images neither holds;
 * </ul>
 *
 * qits-artifacts' rows are pacted with the
 * provider {@code qits-artifacts-goservice}; its recordings are qits-artifacts-goservice's golden
 * masters, whose index names the application {@code qits-artifacts}. The pacts are {@code
 * pacts/qits-mirror-node-daemon_qits-artifacts-goservice.json} and {@code
 * pacts/qits-mirror-node-daemon_qits-mirror-service.json}.
 *
 * <p>{@code anyLength}: how many entries an inventory holds is no contract either side means to
 * hold. The first page is asked with no query, so the recorded request is exactly what is sent.
 */
class InventoryPactTest {

  static final String CONSUMER = "qits-mirror-node-daemon";

  static final GoldenMasters ARTIFACTS = GoldenMasters.of("qits-artifacts-goservice", "qits-artifacts");

  static final GoldenMasters MIRROR = GoldenMasters.of("qits-mirror-service", "qits-mirror");

  static final String FILES_STATE = "stored files a node mirror may cache";
  static final String DIGESTS_STATE = "image digests a node mirror may cache";
  static final String MIRROR_STATE = "a mirror holding one cached image";

  static final Trigger SYNC =
      Trigger.of("call", "call", "InventorySync: at start and every QITS_MIRROR_NODE_INVENTORY_INTERVAL");

  static final GoldenInteraction FILES =
      GoldenInteraction.of(SYNC, FILES_STATE, "listInventoryFiles")
          .consumes("paths[]", "next")
          .anyLength("paths");

  static final GoldenInteraction DIGESTS =
      GoldenInteraction.of(SYNC, DIGESTS_STATE, "listInventoryDigests")
          .consumes("digests[]", "next")
          .anyLength("digests");

  static final GoldenInteraction MIRROR_DIGESTS =
      GoldenInteraction.of(SYNC, MIRROR_STATE, "listInventoryDigests")
          .consumes("digests[]", "next")
          .anyLength("digests");

  static final ConsumerPact ARTIFACTS_PACT =
      ConsumerPact.of(CONSUMER, ARTIFACTS, FILES, DIGESTS);

  static final ConsumerPact MIRROR_PACT = ConsumerPact.of(CONSUMER, MIRROR, MIRROR_DIGESTS);

  @TempDir Path temp;

  private static Inventory inventory() {
    HttpClient http =
        HttpClient.newBuilder()
            .proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    return new Inventory(http, () -> "a-token", Duration.ofSeconds(10));
  }

  @Test
  void theStoredFilesAreReadToTheEnd() {
    ARTIFACTS_PACT.run(
        FILES,
        (url, recorded) -> {
          Inventory.Read read = inventory().read(url + InventorySync.FILES, "paths");
          Inventory.Complete complete = assertInstanceOf(Inventory.Complete.class, read);
          // The mock answers every element as the first recorded one.
          String first = ARTIFACTS.json(FILES_STATE, FILES.operationId()).path("paths").path(0).asText();
          assertEquals(Set.of(first), complete.entries());
          assertTrue(first.startsWith("/artifacts/"), "a path is the URL path a client reads");
        });
  }

  @Test
  void theRegistrysDigestsAreReadToTheEnd() {
    ARTIFACTS_PACT.run(
        DIGESTS,
        (url, recorded) -> {
          Inventory.Read read = inventory().read(url + InventorySync.ARTIFACTS_DIGESTS, "digests");
          Inventory.Complete complete = assertInstanceOf(Inventory.Complete.class, read);
          String first =
              ARTIFACTS.json(DIGESTS_STATE, DIGESTS.operationId()).path("digests").path(0).asText();
          assertEquals(Set.of(first), complete.entries());
          assertTrue(first.startsWith("sha256:"), "a digest is algorithm-prefixed");
        });
  }

  @Test
  void theMirrorsDigestsAreReadToTheEnd() {
    MIRROR_PACT.run(
        MIRROR_DIGESTS,
        (url, recorded) -> {
          Inventory.Read read = inventory().read(url + InventorySync.MIRROR_DIGESTS, "digests");
          Inventory.Complete complete = assertInstanceOf(Inventory.Complete.class, read);
          String first =
              MIRROR.json(MIRROR_STATE, MIRROR_DIGESTS.operationId()).path("digests").path(0).asText();
          assertEquals(Set.of(first), complete.entries());
        });
  }

  @Test
  void theCommittedPactsAreWhatTheRowsWrite() {
    ARTIFACTS_PACT.compareOrWritePactFile();
    MIRROR_PACT.compareOrWritePactFile();
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    ARTIFACTS_PACT.assertEveryInteractionCarriesBothReferences();
    MIRROR_PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(2, ARTIFACTS_PACT.recorded().size(), "every row is recorded: " + ARTIFACTS_PACT.unrecorded());
    assertEquals(1, MIRROR_PACT.recorded().size(), "every row is recorded: " + MIRROR_PACT.unrecorded());
  }
}
