package eu.wohlben.qits.mirrornode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One reading of the projects listing: every repository the mirror holds, and the two ways a
 * repository is addressed — by its storage id (every githost event carries it) and by {@code
 * (project, name)} (every URL does).
 *
 * <p><b>A project is addressed by its id or its slug.</b> qits-githost answers {@code
 * /git/<projectId>/<name>} and {@code /git/<slug>/<name>} alike (the listing's own {@code cloneUrl}
 * spells the slug, a workspace's origin the id), and a push echoes whichever segment the pusher used
 * into its event ({@code PostReceiveEvents.Address}). Both resolve to the one directory, under the
 * id.
 *
 * <p><b>Whole or not, per project and overall</b> (qits-3020). A repository deleted on githost drops
 * out of the listing and githost sends no event for it, so the listing is the only signal that a
 * mirror on disk is no longer wanted. A mirror is removable only where the listing says so in full:
 * its project's repository listing was read with no row skipped, or the projects listing was read
 * with no row skipped and does not name its project at all. A row skipped as odd might have been the
 * very repository on disk, so it makes that listing partial, and a partial listing removes nothing.
 *
 * <p>Immutable: {@link MirrorNode} swaps a whole new one in when the listing is read again.
 */
final class Catalog {

  static final Catalog EMPTY = new Catalog(List.of(), Map.of());

  private final Map<String, Repo> byId = new LinkedHashMap<>();
  private final Map<String, Repo> byAddress = new HashMap<>();
  private final Map<String, String> projectIdBySlug;
  private final Map<String, Boolean> projectsWhole;
  private final boolean listingWhole;

  /**
   * A catalog that removes nothing: no project, and not the projects listing, is known whole.
   *
   * @param repos every repository, in listing order
   * @param projectIdBySlug each project's slug to its id
   */
  Catalog(List<Repo> repos, Map<String, String> projectIdBySlug) {
    this(repos, projectIdBySlug, Map.of(), false);
  }

  /**
   * @param repos every repository, in listing order
   * @param projectIdBySlug each project's slug to its id
   * @param projectsWhole every project the projects listing named, by id, to whether its repository
   *     listing was read with no row skipped
   * @param listingWhole whether the projects listing itself was read with no row skipped
   */
  Catalog(
      List<Repo> repos,
      Map<String, String> projectIdBySlug,
      Map<String, Boolean> projectsWhole,
      boolean listingWhole) {
    this.projectIdBySlug = Map.copyOf(projectIdBySlug);
    this.projectsWhole = Map.copyOf(projectsWhole);
    this.listingWhole = listingWhole;
    for (Repo repo : repos) {
      byId.put(repo.repoId(), repo);
      byAddress.put(repo.projectId() + "/" + repo.name(), repo);
    }
  }

  List<Repo> all() {
    return List.copyOf(byId.values());
  }

  int size() {
    return byId.size();
  }

  Optional<Repo> byId(String repoId) {
    return repoId == null ? Optional.empty() : Optional.ofNullable(byId.get(repoId));
  }

  /**
   * The repository a URL's two segments name. {@code project} may be the project's id or its slug;
   * {@code name} may carry a {@code .git} suffix, which git appends to a submodule's relative url.
   */
  Optional<Repo> byAddress(String project, String name) {
    if (project == null || name == null) {
      return Optional.empty();
    }
    String bare = name.endsWith(".git") ? name.substring(0, name.length() - 4) : name;
    Repo direct = byAddress.get(project + "/" + bare);
    if (direct != null) {
      return Optional.of(direct);
    }
    String projectId = projectIdBySlug.get(project);
    return projectId == null
        ? Optional.empty()
        : Optional.ofNullable(byAddress.get(projectId + "/" + bare));
  }

  /**
   * The repository a githost event is about: by {@code repoId} first, because it is the one field
   * every event carries and the storage key the listing shares with githost; by the push URL's
   * {@code (projectId, repoName)} only when the id is unknown here. Those two are null on a push to
   * the id-addressed URL, which the id alone then answers.
   */
  Optional<Repo> resolve(RepoEvent event) {
    return byId(event.repoId()).or(() -> byAddress(event.projectId(), event.repoName()));
  }

  /**
   * Whether the mirror {@code <projectId>/<name>.git} on disk may be removed: the listing does not
   * name it, and says so in full — its project's repository listing is whole, or the whole projects
   * listing does not name its project.
   */
  boolean removable(String projectId, String name) {
    if (byAddress.containsKey(projectId + "/" + name)) {
      return false;
    }
    Boolean projectWhole = projectsWhole.get(projectId);
    return projectWhole == null ? listingWhole : projectWhole;
  }
}
