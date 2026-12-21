package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonObject;
import java.util.Optional;
import java.util.Set;

/**
 * A githost event, as far as the mirror cares. It follows two kinds.
 *
 * <p><b>A push</b> says which repository moved: qits-githost's {@code githost-events} ({@code
 * SCMPublishCommit}, {@code SCMPublishTag}, {@code SCMDeleteBranch}, {@code SCMDeleteTag}), every
 * one carrying {@code repoId}, {@code projectId} and {@code repoName}, the last two null on a push
 * to the id-addressed URL.
 *
 * <p><b>A lifecycle event</b> says that a repository's <em>name</em> changed ({@code
 * RepositoryArchived}, which a restore sends too, {@code RepositoryUnarchived}, {@code
 * RepositoryRenamed}) or that it is gone ({@code RepositoryDeleted}). It names the repository as
 * {@code repositoryId} (not {@code repoId}) and the name it now has as {@code newName} ({@code
 * name} on a deletion); {@code projectId} may be a slug. The mirror does not act on what the
 * payload says — an archived repository is never pushed to again, so there is no fetch to resolve —
 * it only reads the listing again ({@link #lifecycle()}), so the payload may carry little, as long
 * as it is a JSON object.
 *
 * <p>The stream's {@code data:} is qits-events' {@code EventCreated} envelope — {@code name}, and
 * {@code payload} as a JSON <em>string</em> that has to be read a second time (qits checkout-daemon's
 * {@code ReleaseWatcher.payload}); an object payload is read as it is.
 */
record RepoEvent(String name, String repoId, String projectId, String repoName) {

  static final Set<String> PUSH_NAMES =
      Set.of("SCMPublishCommit", "SCMPublishTag", "SCMDeleteBranch", "SCMDeleteTag");

  static final Set<String> LIFECYCLE_NAMES =
      Set.of("RepositoryArchived", "RepositoryUnarchived", "RepositoryRenamed", "RepositoryDeleted");

  /** The query the stream is opened with, the eight names in a fixed order. */
  static final String NAMES_QUERY =
      "SCMPublishCommit,SCMPublishTag,SCMDeleteBranch,SCMDeleteTag,"
          + "RepositoryArchived,RepositoryUnarchived,RepositoryRenamed,RepositoryDeleted";

  /**
   * The event one frame carries, or empty for anything else: another event's name, a payload that
   * is not JSON, or a push without a {@code repoId} or an address to resolve. A lifecycle event
   * needs only a JSON object payload.
   */
  static Optional<RepoEvent> of(String data) {
    JsonObject envelope = object(data);
    if (envelope == null) {
      return Optional.empty();
    }
    String name = text(envelope, "name");
    if (name == null || !PUSH_NAMES.contains(name) && !LIFECYCLE_NAMES.contains(name)) {
      return Optional.empty();
    }
    Object raw = envelope.getValue("payload");
    JsonObject payload =
        raw instanceof JsonObject inline ? inline : raw instanceof String s ? object(s) : null;
    if (payload == null) {
      return Optional.empty();
    }
    if (LIFECYCLE_NAMES.contains(name)) {
      String renamed = text(payload, "newName");
      return Optional.of(
          new RepoEvent(
              name,
              text(payload, "repositoryId"),
              text(payload, "projectId"),
              renamed != null ? renamed : text(payload, "name")));
    }
    RepoEvent event =
        new RepoEvent(
            name, text(payload, "repoId"), text(payload, "projectId"), text(payload, "repoName"));
    if (event.repoId() == null && (event.projectId() == null || event.repoName() == null)) {
      return Optional.empty();
    }
    return Optional.of(event);
  }

  /** Whether this is a repository lifecycle event rather than a push. */
  boolean lifecycle() {
    return LIFECYCLE_NAMES.contains(name);
  }

  /** How a log line names the repository the event is about. */
  String label() {
    if (projectId != null && repoName != null) {
      return projectId + "/" + repoName;
    }
    return repoId != null ? "id " + repoId : "an unnamed repository";
  }

  private static JsonObject object(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      return new JsonObject(text);
    } catch (RuntimeException notAnObject) {
      return null;
    }
  }

  private static String text(JsonObject json, String field) {
    Object value = json.getValue(field);
    return value instanceof String s && !s.isBlank() ? s : null;
  }
}
