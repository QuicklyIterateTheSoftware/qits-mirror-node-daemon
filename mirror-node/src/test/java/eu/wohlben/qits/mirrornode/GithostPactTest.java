package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>What the mirror asks the githost, and why</b> (qits-3387): each project's repositories, {@code
 * listProjectRepositoryRecords} — {@code GET /githost/api/projects/{projectId}/repositories} — read
 * by {@link ProjectsDirectory} at start-up and on every stream reconnect, for {@code
 * entries[].repository.{id, projectId, name}}. Recorded in the state {@value #STATE}. The pact is
 * {@code pacts/qits-mirror-node-daemon_qits-githost-goservice.json}.
 *
 * <p>{@code anyLength("entries")}: how many repositories a project has is no contract either side
 * means to hold.
 */
class GithostPactTest {

  static final String CONSUMER = "qits-mirror-node-daemon";

  static final GoldenMasters GITHOST = GoldenMasters.of("qits-githost-goservice", "qits-githost");

  static final String STATE = "a project with a wrapper repository";

  static final GoldenInteraction REPOSITORIES =
      GoldenInteraction.of(
              Trigger.of(
                  "call", "call", "MirrorNode: the listing, at start-up and on every stream reconnect"),
              STATE,
              "listProjectRepositoryRecords")
          .consumes("entries[].repository.id", "entries[].repository.projectId", "entries[].repository.name")
          .anyLength("entries");

  static final ConsumerPact PACT = ConsumerPact.of(CONSUMER, GITHOST, REPOSITORIES);

  @Test
  void aProjectsRepositoriesAreReadFromTheGithost() {
    PACT.run(
        REPOSITORIES,
        (url, recorded) -> {
          HttpClient http =
              HttpClient.newBuilder()
                  .proxy(ProxySelector.of(null))
                  .connectTimeout(Duration.ofSeconds(5))
                  .build();
          ProjectsDirectory directory =
              new ProjectsDirectory(http, "http://projects.invalid", url, () -> "a-token");
          List<Repo> repos = directory.repositories(recorded.params().get("projectId"));
          assertFalse(repos.isEmpty(), "the project's repositories are mirrored");
          // The mock answers every element as the first recorded one.
          var first = GITHOST.json(STATE, REPOSITORIES.operationId()).path("entries").path(0).path("repository");
          for (Repo repo : repos) {
            assertEquals(
                new Repo(first.path("id").asText(), first.path("projectId").asText(), first.path("name").asText()),
                repo);
          }
        });
  }

  @Test
  void everyRecordedRowIsOneTheMirrorHolds() throws Exception {
    // The whole recording, not the mock's copy of its first element: each row the githost answers in
    // this state becomes a repository, in order.
    List<Repo> expected = new ArrayList<>();
    for (var entry : GITHOST.json(STATE, REPOSITORIES.operationId()).path("entries")) {
      var row = entry.path("repository");
      expected.add(new Repo(row.path("id").asText(), row.path("projectId").asText(), row.path("name").asText()));
    }
    assertEquals(3, expected.size(), "the state records three rows");
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(1, PACT.recorded().size(), "the row is recorded: " + PACT.unrecorded());
  }
}
