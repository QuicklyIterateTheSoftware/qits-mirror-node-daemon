package eu.wohlben.qits.mirrornode;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the artifacts part may do with a request path (qits-3004): refuse it, cache its answer, or
 * forward it every time.
 *
 * <p><b>Only files that never change once published are cached.</b> The mirror is a pull-through
 * cache with no invalidation at all, so caching anything that moves — a {@code maven-metadata.xml},
 * a SNAPSHOT, an npm packument, Go's {@code @v/list} or {@code @latest} — would make a node serve an
 * older "latest" than the platform, for ever. Everything this class cannot positively recognise as
 * immutable is forwarded: a missed cache costs a round trip, a wrong one costs a wrong build.
 *
 * <p>The classifier works on the shape of the file, not on the repository prefix ({@code
 * /artifacts/maven/maven}, {@code /mirror/maven/central}, …), because the paths are forwarded
 * verbatim and a repository added upstream later must be covered without a change here. The one
 * exception is {@link #BASELINE_BLOB}.
 */
final class ArtifactPaths {

  /** What is done with a request. */
  enum Kind {
    /** An upstream 200 to a GET is stored and served from disk afterwards. */
    CACHE,
    /** Always asked upstream; never stored. */
    FORWARD
  }

  /**
   * What follows {@code <artifact>-<base>-} in a timestamped snapshot file: {@code
   * <yyyyMMdd.HHmmss>-<build>}, then the extension or a classifier.
   */
  private static final Pattern TIMESTAMPED = Pattern.compile("\\d{8}\\.\\d{6}-\\d+[.-].+");

  /**
   * One npm scoped name as npm and pnpm send it in a packument request, {@code @scope%2fname}: the
   * only encoded slash accepted, because refusing it would refuse every {@code @qits/…} packument.
   * Such a path holds a {@code %} and is therefore never cached, so it never names a file on disk;
   * both halves start with a letter or digit, as npm names do, so neither can be {@code ..}.
   */
  private static final Pattern NPM_SCOPED =
      Pattern.compile("@[A-Za-z0-9][A-Za-z0-9._~-]*%2[Ff][A-Za-z0-9][A-Za-z0-9._~-]*");

  /**
   * A canonical Go module version as the go command escapes it in a proxy path (qits-3308): {@code
   * vMAJOR.MINOR.PATCH}, an optional pre-release (pseudo-versions included), an optional {@code
   * +incompatible}; an upper-case letter is spelled {@code !} and its lower-case form. Only such a
   * version names a file that never changes. go asks {@code @v/<query>.info} for a query too — a
   * branch, a tag that may move, a commit prefix — and the answer to that moves.
   */
  private static final Pattern GO_VERSION =
      Pattern.compile(
          "v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"
              + "(-[0-9a-z!-]+(\\.[0-9a-z!-]+)*)?(\\+incompatible)?");

  /**
   * A picture baseline, named by the sha256 of its bytes. A web app's release reads thousands of
   * them (qits-5367). It is this one repository only: the other blobs, a CI run's caches and
   * artifacts, may be large and are read once.
   */
  private static final Pattern BASELINE_BLOB =
      Pattern.compile("/artifacts/api/repositories/ci-baselines/blobs/([0-9a-f]{64})");

  /** qits-artifacts' Go repositories on the registry part: {@code /artifacts/go/<repository>/…}. */
  static final String HOSTED_GO = "/artifacts/go/";

  private ArtifactPaths() {}

  /**
   * Whether {@code path} is in a PyPI or Hugging Face repository (qits-4723). These are only ever
   * relayed: a file in a model repository may have any name, one that looks like a Maven release on
   * a moving branch too, and a PyPI index answers JSON or HTML by {@code Accept}. A model file is
   * also too large to be downloaded whole before the first byte is sent.
   */
  static boolean relayed(String path) {
    return path.startsWith("/artifacts/pypi/") || path.startsWith("/artifacts/huggingface/");
  }

  /**
   * The module a hosted Go lookup names, unescaped, when {@code path} (on the registry part) is one
   * that qits-artifacts can answer only for a module under the platform's prefix (qits-3357), and
   * that prefix is not the module's: then the answer is a 404 and the node gives it itself, without
   * asking the platform. Null in every other case, and the path is handled as before.
   *
   * <p>The lookups are the module forms of the GOPROXY protocol under {@code
   * /artifacts/go/<repository>/<module>/}: {@code @v/list}, {@code @latest} and {@code @v/<file>}
   * ({@code .info}, {@code .mod}, {@code .zip}, for a version or a query alike). Every Go repository
   * of qits-artifacts is hosted (it runs no Go proxy profile), and a hosted repository takes only
   * modules under {@code qits.artifacts.go.internal-module-prefix}; so outside the prefix each of
   * these is a 404 there too, which go falls through to the next GOPROXY entry on.
   *
   * Only the hosted Go repository ({@code go}) rejects modules outside the platform's prefix
   * ({@code qits.artifacts.go.internal-module-prefix}); the pull-through Go proxy ({@code golang})
   * serves every external module and must never be short-circuited here.
   *
   * <p>The module is compared as qits-artifacts compares it: unescaped ({@code !x} is {@code X}),
   * equal to the prefix or under it at a {@code /}. A path with a {@code %}, an escaping go never
   * writes (a capital letter, a {@code !} not before a lower-case letter), the checksum database
   * ({@code sumdb/…}), or no prefix at all ({@code null}) is not judged here: it is forwarded.
   */
  static String foreignGoModule(String path, String prefix) {
    if (prefix == null || path == null || !path.startsWith(HOSTED_GO) || path.indexOf('%') >= 0) {
      return null;
    }
    // <repository>/<module…>/@latest  or  <repository>/<module…>/@v/<file>
    List<String> segments = List.of(path.substring(HOSTED_GO.length()).split("/", -1));
    // Only the hosted Go repository ("go") rejects modules outside the platform's prefix;
    // the pull-through Go proxy ("golang") serves every external module.
    if (!"go".equals(segments.get(0))) {
      return null;
    }
    int n = segments.size();
    int moduleEnd;
    if (n >= 3 && "@latest".equals(segments.get(n - 1))) {
      moduleEnd = n - 1;
    } else if (n >= 4 && "@v".equals(segments.get(n - 2)) && !segments.get(n - 1).isEmpty()) {
      moduleEnd = n - 2;
    } else {
      return null;
    }
    List<String> module = segments.subList(1, moduleEnd);
    if ("sumdb".equals(module.get(0)) || module.stream().anyMatch(s -> s.isEmpty() || s.startsWith("@"))) {
      return null;
    }
    String unescaped = unescapeGo(String.join("/", module));
    if (unescaped == null) {
      return null;
    }
    String trimmed = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    boolean under = unescaped.equals(trimmed) || unescaped.startsWith(trimmed + "/");
    return under ? null : unescaped;
  }

  /**
   * Go's module path escaping undone: {@code !x} is {@code X}. Null for what go never writes: a
   * capital letter, or a {@code !} not followed by a lower-case letter.
   */
  static String unescapeGo(String escaped) {
    StringBuilder out = new StringBuilder(escaped.length());
    for (int i = 0; i < escaped.length(); i++) {
      char c = escaped.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        return null;
      }
      if (c == '!') {
        if (i + 1 >= escaped.length()) {
          return null;
        }
        char next = escaped.charAt(++i);
        if (next < 'a' || next > 'z') {
          return null;
        }
        out.append((char) (next - ('a' - 'A')));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * Null when {@code path} (the part after {@code /artifacts/<part>}, starting with {@code /},
   * still percent-encoded, without its query) may be forwarded and stored; otherwise why not, for
   * the 400. Refused: an empty or absolute path (an empty segment), {@code .} and {@code ..} in any
   * spelling, a backslash, a NUL, and an encoded slash or backslash other than an npm scoped name.
   * A {@link #relayed} path may end in a slash, as every PyPI index page does.
   */
  static String refusal(String path) {
    if (path == null || path.length() < 2 || path.charAt(0) != '/') {
      return "an artifact path is required";
    }
    if (path.indexOf('\\') >= 0) {
      return "a backslash is not allowed in an artifact path";
    }
    int end = path.length() - (relayed(path) && path.endsWith("/") ? 1 : 0);
    for (String segment : path.substring(1, end).split("/", -1)) {
      if (segment.isEmpty()) {
        return "an empty or absolute path segment is not allowed";
      }
      String lower = segment.toLowerCase(Locale.ROOT);
      if (lower.contains("%5c") || lower.contains("%00")) {
        return "an encoded backslash or NUL is not allowed";
      }
      if (lower.contains("%2f") && !NPM_SCOPED.matcher(segment).matches()) {
        return "an encoded slash is not allowed outside an npm scoped name";
      }
      String decoded = lower.replace("%2e", ".");
      if (".".equals(decoded) || "..".equals(decoded)) {
        return "'.' and '..' are not allowed in an artifact path";
      }
    }
    return null;
  }

  /** The sha256 the bytes of a picture baseline must have, null for every other path. */
  static String baselineDigest(String path) {
    Matcher blob = BASELINE_BLOB.matcher(path);
    return blob.matches() ? blob.group(1) : null;
  }

  /**
   * The store part that keeps {@code path} of {@code part}. The baselines are in the capped one:
   * they grow by hundreds of MB a day, and qits-artifacts neither deletes them nor lists them for
   * the inventory sync, which keeps the registry part small.
   */
  static String storedIn(String part, String path) {
    return baselineDigest(path) == null ? part : ArtifactStore.MIRROR;
  }

  /**
   * Whether an answer for {@code path} may be cached. {@code hasQuery}: any query string makes the
   * answer the upstream's to compute, so it is forwarded.
   */
  static Kind classify(String path, boolean hasQuery) {
    if (hasQuery || path.indexOf('%') >= 0 || relayed(path)) {
      return Kind.FORWARD;
    }
    if (baselineDigest(path) != null) {
      return Kind.CACHE;
    }
    List<String> segments = List.of(path.substring(1).split("/"));
    int n = segments.size();
    String file = segments.get(n - 1);
    if (file.startsWith(".")) {
      // Never a published file, and the store's own temporary names start with a dot.
      return Kind.FORWARD;
    }
    // Go: the checksum database proxy moves, and so do @v/list and @latest.
    if (segments.contains("sumdb") || "@latest".equals(file)) {
      return Kind.FORWARD;
    }
    if (n >= 2 && "@v".equals(segments.get(n - 2))) {
      if ("list".equals(file)) {
        return Kind.FORWARD;
      }
      int dot = file.lastIndexOf('.');
      String extension = dot < 0 ? "" : file.substring(dot);
      boolean versionFile =
          ".info".equals(extension) || ".mod".equals(extension) || ".zip".equals(extension);
      return versionFile && GO_VERSION.matcher(file.substring(0, dot)).matches()
          ? Kind.CACHE
          : Kind.FORWARD;
    }
    // npm: a tarball, <name>/-/<file>.tgz (scoped: @scope/name/-/name-1.0.0.tgz).
    if (n >= 2 && "-".equals(segments.get(n - 2))) {
      return file.endsWith(".tgz") ? Kind.CACHE : Kind.FORWARD;
    }
    // Maven: metadata moves; a file named -SNAPSHOT is whatever was deployed last.
    if (file.startsWith("maven-metadata") || file.contains("-SNAPSHOT")) {
      return Kind.FORWARD;
    }
    // Maven: <group…>/<artifact>/<version>/<artifact>-<version>[-classifier].<ext>[.sha1|.asc…].
    if (n >= 4) {
      String artifact = segments.get(n - 3);
      String version = segments.get(n - 2);
      if (version.endsWith("-SNAPSHOT")) {
        String base = version.substring(0, version.length() - "-SNAPSHOT".length());
        String prefix = artifact + "-" + base + "-";
        return file.startsWith(prefix)
                && TIMESTAMPED.matcher(file.substring(prefix.length())).matches()
            ? Kind.CACHE
            : Kind.FORWARD;
      }
      String prefix = artifact + "-" + version;
      if (file.length() > prefix.length()
          && file.startsWith(prefix)
          && (file.charAt(prefix.length()) == '.' || file.charAt(prefix.length()) == '-')) {
        return Kind.CACHE;
      }
    }
    return Kind.FORWARD;
  }
}
