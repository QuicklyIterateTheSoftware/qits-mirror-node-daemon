package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonObject;
import java.util.Optional;
import java.util.Set;

/**
 * A githost push, as far as the mirror cares: which repository moved. The four events it follows
 * are qits-githost's {@code githost-events} ({@code SCMPublishCommit}, {@code SCMPublishTag}, {@code
 * SCMDeleteBranch}, {@code SCMDeleteTag}); every one carries {@code repoId}, {@code projectId} and
 * {@code repoName}, the last two null on a push to the id-addressed URL.
 *
 * <p>The stream's {@code data:} is qits-events' {@code EventCreated} envelope — {@code name}, and
 * {@code payload} as a JSON <em>string</em> that has to be read a second time (qits checkout-daemon's
 * {@code ReleaseWatcher.payload}); an object payload is read as it is.
 */
record RepoEvent(String name, String repoId, String projectId, String repoName) {

  static final Set<String> NAMES =
      Set.of("SCMPublishCommit", "SCMPublishTag", "SCMDeleteBranch", "SCMDeleteTag");

  /** The query the stream is opened with, the four names in a fixed order. */
  static final String NAMES_QUERY = "SCMPublishCommit,SCMPublishTag,SCMDeleteBranch,SCMDeleteTag";

  /**
   * The event one frame carries, or empty for anything else: another event's name, a payload that
   * is not JSON, or one without a {@code repoId} or an address to resolve.
   */
  static Optional<RepoEvent> of(String data) {
    JsonObject envelope = object(data);
    if (envelope == null) {
      return Optional.empty();
    }
    String name = text(envelope, "name");
    if (name == null || !NAMES.contains(name)) {
      return Optional.empty();
    }
    Object raw = envelope.getValue("payload");
    JsonObject payload =
        raw instanceof JsonObject inline ? inline : raw instanceof String s ? object(s) : null;
    if (payload == null) {
      return Optional.empty();
    }
    RepoEvent event =
        new RepoEvent(
            name, text(payload, "repoId"), text(payload, "projectId"), text(payload, "repoName"));
    if (event.repoId() == null && (event.projectId() == null || event.repoName() == null)) {
      return Optional.empty();
    }
    return Optional.of(event);
  }

  /** How a log line names the repository the event is about. */
  String label() {
    return projectId != null && repoName != null ? projectId + "/" + repoName : "id " + repoId;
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
