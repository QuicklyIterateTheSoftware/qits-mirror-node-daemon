package eu.wohlben.qits.mirrornode;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Points an npm packument's {@code dist.tarball} urls at the node mirror (qits-3004).
 *
 * <p>qits-artifacts and qits-mirror write absolute tarball urls on their own origin, so a client
 * that read the packument through the mirror would fetch every tarball past it. Every {@code
 * "tarball": "<upstream origin>/…"} is rewritten to {@code http://<Host>/artifacts/<part>/…}, the
 * rest of the url kept, so tarballs come through the cache. A url on any other origin is left alone.
 *
 * <p>Textual, not a JSON tree: a full packument of a popular package runs to tens of megabytes, a
 * parsed tree to several times that, and the container has 512 MiB. The body is read as ISO-8859-1,
 * one char per byte, so UTF-8 outside the matched ASCII is carried through byte for byte.
 */
final class PackumentRewriter {

  private final Pattern pattern;
  private final Map<String, String> localByOrigin;

  /**
   * @param localByOrigin each upstream origin, without a trailing slash, to the mirror's prefix that
   *     replaces it, also without one
   */
  PackumentRewriter(Map<String, String> localByOrigin) {
    this.localByOrigin = Map.copyOf(localByOrigin);
    StringBuilder origins = new StringBuilder();
    for (String origin : localByOrigin.keySet()) {
      origins.append(origins.isEmpty() ? "" : "|").append(Pattern.quote(origin));
    }
    this.pattern = Pattern.compile("(\"tarball\"\\s*:\\s*\")(" + origins + ")/");
  }

  /** The body with every matching tarball url rewritten; the same array when none matched. */
  byte[] rewrite(byte[] body) {
    String text = new String(body, StandardCharsets.ISO_8859_1);
    Matcher matcher = pattern.matcher(text);
    if (!matcher.find()) {
      return body;
    }
    StringBuilder out = new StringBuilder(text.length() + 1024);
    do {
      String local = localByOrigin.get(matcher.group(2));
      matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(1) + local + "/"));
    } while (matcher.find());
    matcher.appendTail(out);
    return out.toString().getBytes(StandardCharsets.ISO_8859_1);
  }
}
