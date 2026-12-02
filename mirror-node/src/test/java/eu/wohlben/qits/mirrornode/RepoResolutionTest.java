package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** From a stream frame to the repository the mirror fetches: {@link RepoEvent} and {@link Catalog}. */
class RepoResolutionTest {

  static final String PROJECT = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  static final Repo CI = new Repo("repo-ci", PROJECT, "qits-ci-service");
  static final Repo LANDING = new Repo("repo-landing", PROJECT, "qits-landing-app");
  static final Repo OTHER = new Repo("repo-other", "other-project", "qits-ci-service");

  static final Catalog CATALOG =
      new Catalog(List.of(CI, LANDING, OTHER), Map.of("qits", PROJECT, "other", "other-project"));

  /** The envelope qits-events streams: EventCreated, its payload a JSON string. */
  static String frame(String name, String repoId, String projectId, String repoName) {
    JsonObject payload =
        new JsonObject()
            .put("eventId", "e-1")
            .put("repoId", repoId)
            .put("projectId", projectId)
            .put("repoName", repoName)
            .put("branch", "main")
            .put("sha", "0123456789abcdef0123456789abcdef01234567");
    return new JsonObject()
        .put("id", "01a2")
        .put("name", name)
        .put("occurredAt", "2026-12-02T10:00:00Z")
        .put("payload", payload.encode())
        .put("publisher", "qits-githost")
        .encode();
  }

  private static Optional<Repo> resolve(String data) {
    return RepoEvent.of(data).flatMap(CATALOG::resolve);
  }

  @Test
  void aPushToTheProjectScopedUrlResolvesToItsRepository() {
    assertEquals(
        Optional.of(CI), resolve(frame("SCMPublishCommit", "repo-ci", PROJECT, "qits-ci-service")));
  }

  @Test
  void aPushToTheIdAddressedUrlResolvesByRepoIdAlone() {
    // PostReceiveEvents.Address: projectId and repoName are null on the id-addressed scheme.
    assertEquals(
        Optional.of(LANDING), resolve(frame("SCMPublishTag", "repo-landing", null, null)));
  }

  @Test
  void theRepoIdWinsOverAnAddressThatNamesAnotherRepository() {
    assertEquals(
        Optional.of(LANDING),
        resolve(frame("SCMDeleteBranch", "repo-landing", PROJECT, "qits-ci-service")));
  }

  @Test
  void anUnknownRepoIdFallsBackToTheAddressAndTheSlugNamesTheProject() {
    assertEquals(
        Optional.of(CI), resolve(frame("SCMDeleteTag", "unknown", "qits", "qits-ci-service")));
    assertEquals(
        Optional.of(OTHER), resolve(frame("SCMDeleteTag", "unknown", "other", "qits-ci-service")));
  }

  @Test
  void aRepositoryTheListingDoesNotNameResolvesToNothing() {
    Optional<RepoEvent> event = RepoEvent.of(frame("SCMPublishCommit", "new-repo", null, null));
    assertTrue(event.isPresent(), "the event itself is read");
    assertTrue(CATALOG.resolve(event.get()).isEmpty());
  }

  @Test
  void otherEventsAndUnreadableFramesAreNotRepositoryEvents() {
    assertTrue(RepoEvent.of(frame("SCMRelease", "repo-ci", PROJECT, "qits-ci-service")).isEmpty());
    assertTrue(RepoEvent.of("not json").isEmpty());
    assertTrue(RepoEvent.of("{\"name\":\"SCMPublishCommit\",\"payload\":\"not json\"}").isEmpty());
    assertTrue(RepoEvent.of(frame("SCMPublishCommit", null, null, null)).isEmpty());
  }

  @Test
  void anObjectPayloadIsReadAsItIs() {
    String inline =
        new JsonObject()
            .put("name", "SCMPublishCommit")
            .put("payload", new JsonObject().put("repoId", "repo-ci"))
            .encode();
    assertEquals(Optional.of(CI), resolve(inline));
  }

  @Test
  void aUrlAddressesARepositoryByProjectIdOrSlugWithOrWithoutTheGitSuffix() {
    assertEquals(Optional.of(CI), CATALOG.byAddress(PROJECT, "qits-ci-service"));
    assertEquals(Optional.of(CI), CATALOG.byAddress("qits", "qits-ci-service.git"));
    assertEquals(Optional.of(OTHER), CATALOG.byAddress("other-project", "qits-ci-service"));
    assertTrue(CATALOG.byAddress("qits", "qits-unknown").isEmpty());
    assertTrue(CATALOG.byAddress("nobody", "qits-ci-service").isEmpty());
  }

  @Test
  void aRepositoryWhoseNameIsNotAPathSegmentIsRefused() {
    for (String name : List.of("..", ".hidden", "a/b", "x.git", "", "a b")) {
      try {
        new Repo("id", PROJECT, name);
        throw new AssertionError("accepted " + name);
      } catch (IllegalArgumentException expected) {
        // refused
      }
    }
  }
}
