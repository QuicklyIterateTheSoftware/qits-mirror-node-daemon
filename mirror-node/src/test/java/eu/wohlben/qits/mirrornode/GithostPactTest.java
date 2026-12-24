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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>What the mirror asks the githost, and why</b> (qits-3387): each project's repositories, {@code
 * listProjectRepositoryRecords} — {@code GET /githost/api/projects/{projectSlug}/repositories} — read
 * by {@link ProjectsDirectory} at start-up and on every stream reconnect, for {@code
 * entries[].repository.{id, projectSlug, name}}. Recorded in the state {@value #STATE}. The pact is
 * {@code pacts/qits-mirror-node-daemon_qits-githost-goservice.json}.
 *
 * <p>{@code anyLength("entries")}: how many repositories a project has is no contract either side
 * means to hold.
 */
class GithostPactTest {

  /** The project's id, which qits-projects answers and the githost is not asked for. */
  static final String PROJECT = "00000000-0000-4000-8000-0000000000aa";

  static final String CONSUMER = "qits-mirror-node-daemon";

  static final GoldenMasters GITHOST = GoldenMasters.of("qits-githost-goservice", "qits-githost");

  static final String STATE = "a project with a wrapper repository, asked for by its slug";

  static final GoldenInteraction REPOSITORIES =
      GoldenInteraction.of(
              Trigger.of(
                  "call", "call", "MirrorNode: the listing, at start-up and on every stream reconnect"),
              STATE,
              "listProjectRepositoryRecords")
          .consumes("entries[].repository.id", "entries[].repository.projectSlug", "entries[].repository.name")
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
          List<Repo> repos = directory.repositories(PROJECT, recorded.params().get("projectSlug"));
          assertFalse(repos.isEmpty(), "the project's repositories are mirrored");
          // The mock answers every element as the first recorded one.
          var first = GITHOST.json(STATE, REPOSITORIES.operationId()).path("entries").path(0).path("repository");
          for (Repo repo : repos) {
            assertEquals(
                new Repo(first.path("id").asText(), PROJECT, first.path("name").asText()), repo);
          }
        });
  }

  @Test
  void everyRecordedRowCarriesTheSlugItIsJoinedBy() {
    // The whole recording, not the mock's copy of its first element.
    int rows = 0;
    for (var entry : GITHOST.json(STATE, REPOSITORIES.operationId()).path("entries")) {
      assertEquals("contract", entry.path("repository").path("projectSlug").asText());
      rows++;
    }
    assertEquals(3, rows, "the state records three rows");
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
