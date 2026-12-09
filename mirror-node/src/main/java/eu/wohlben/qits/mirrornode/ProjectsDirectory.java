package eu.wohlben.qits.mirrornode;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jboss.logging.Logger;

/**
 * Reads every repository of every project: the projects from qits-projects, {@code GET
 * /projects/api/projects}, then each project's repositories from the githost, {@code GET
 * /githost/api/projects/{id}/repositories}, which answers the same {@code entries[].repository}
 * since the githost owns the repository rows (qits-3387). Both APIs admit {@code qits:agent}, the
 * mirror client's one role, and both get the same bearer.
 *
 * <p><b>"Every non-archived repository" is every repository the door lists.</b> The archived state is
 * {@code repository.archived} in each repository's own {@code .config/qits/repository.yml}
 * (qits-1784), and the listing does not carry it; reading it would mean cloning first. An archived
 * repository is therefore mirrored like any other: it costs disk, never correctness, because a
 * workspace that clones it would otherwise have gone to githost.
 *
 * <p>A row whose id, project or name is not a plain path segment ({@link Repo#SEGMENT}) is skipped
 * with a warning rather than failing the listing: one odd name must not cost the node its mirror.
 */
final class ProjectsDirectory {

  private static final Logger LOG = Logger.getLogger(ProjectsDirectory.class);

  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  private final HttpClient http;
  private final String projectsUrl;
  private final String githostUrl;
  private final TokenSource bearer;

  /**
   * @param projectsUrl qits-projects' origin, {@code https://projects.qits.<d>}
   * @param githostUrl the githost's origin for its APIs, {@code https://githost.qits.<d>}
   */
  ProjectsDirectory(HttpClient http, String projectsUrl, String githostUrl, TokenSource bearer) {
    this.http = http;
    this.projectsUrl = projectsUrl;
    this.githostUrl = githostUrl;
    this.bearer = bearer;
  }

  /**
   * The whole listing, or an exception: a partial one is never answered. A row skipped as odd is
   * recorded in the catalog as that listing not being whole, so nothing is removed on its account
   * (qits-3020).
   */
  Catalog list() throws IOException, InterruptedException {
    JsonObject projects = get(projectsUrl + "/projects/api/projects");
    List<Repo> repos = new ArrayList<>();
    Map<String, String> slugs = new HashMap<>();
    Map<String, Boolean> whole = new HashMap<>();
    Rows<JsonObject> projectRows = objects(projects.getValue("entries"), "project");
    boolean listingWhole = projectRows.whole();
    for (JsonObject project : projectRows.rows()) {
      String projectId = project.getValue("id") instanceof String id ? id : null;
      if (!Repo.segment(projectId)) {
        LOG.warnf("the projects listing names a project id that is not a path segment; skipped");
        listingWhole = false;
        continue;
      }
      if (project.getValue("slug") instanceof String slug && Repo.segment(slug)) {
        slugs.put(slug, projectId);
      }
      Rows<Repo> projectRepos = repositoryRows(projectId);
      repos.addAll(projectRepos.rows());
      whole.merge(projectId, projectRepos.whole(), Boolean::logicalAnd);
    }
    return new Catalog(repos, slugs, whole, listingWhole);
  }

  /** One listing's rows, and whether none of its rows was skipped. */
  record Rows<T>(List<T> rows, boolean whole) {}

  /**
   * One project's repositories, from the githost. Any answer but a 200 with an {@code entries}
   * array is an exception, so {@link #list} answers no partial listing.
   */
  List<Repo> repositories(String projectId) throws IOException, InterruptedException {
    return repositoryRows(projectId).rows();
  }

  private Rows<Repo> repositoryRows(String projectId) throws IOException, InterruptedException {
    JsonObject listing =
        get(
            githostUrl
                + "/githost/api/projects/"
                + URLEncoder.encode(projectId, StandardCharsets.UTF_8)
                + "/repositories");
    Rows<JsonObject> rows = objects(listing.getValue("entries"), "repository");
    boolean whole = rows.whole();
    List<Repo> repos = new ArrayList<>();
    for (JsonObject repository : rows.rows()) {
      try {
        repos.add(
            new Repo(
                repository.getString("id"),
                // The row's own projectId when it says one, which is always the id.
                Objects.requireNonNullElse(repository.getString("projectId"), projectId),
                repository.getString("name")));
      } catch (IllegalArgumentException | ClassCastException odd) {
        whole = false;
        LOG.warnf(
            "the repository listing of project %s has a row the mirror cannot hold (%s); skipped",
            projectId,
            odd.getMessage());
      }
    }
    return new Rows<>(repos, whole);
  }

  /** Each {@code entries[i].<field>} that is an object; any other entry makes the rows partial. */
  private static Rows<JsonObject> objects(Object entries, String field) throws IOException {
    if (!(entries instanceof JsonArray array)) {
      throw new IOException("the answer carries no entries array");
    }
    List<JsonObject> out = new ArrayList<>();
    boolean whole = true;
    for (Object entry : array) {
      if (entry instanceof JsonObject row && row.getValue(field) instanceof JsonObject inner) {
        out.add(inner);
      } else {
        whole = false;
      }
    }
    return new Rows<>(out, whole);
  }

  private JsonObject get(String url) throws IOException, InterruptedException {
    HttpResponse<String> response = send(url);
    if (response.statusCode() == 401) {
      // A token revoked or rotated under a still-valid expiry: mint again once, then believe it.
      bearer.invalidate();
      response = send(url);
    }
    if (response.statusCode() != 200) {
      throw new IOException(url + " answered " + response.statusCode());
    }
    try {
      return new JsonObject(response.body());
    } catch (RuntimeException notJson) {
      throw new IOException(url + " answered something that is not a JSON object");
    }
  }

  private HttpResponse<String> send(String url) throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(TIMEOUT)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + bearer.token())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
