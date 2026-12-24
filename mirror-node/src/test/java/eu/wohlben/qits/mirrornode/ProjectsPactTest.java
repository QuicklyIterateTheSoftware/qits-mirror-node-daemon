package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>What the mirror asks qits-projects, and why</b> (qits-4874): every project, {@code
 * listProjects} — {@code GET /projects/api/projects} — read by {@link ProjectsDirectory} for {@code
 * entries[].project.{id, slug}}. The slug asks the githost for the project's repositories and is one
 * way a clone addresses it; the id is the other way, and names its directory on disk.
 */
class ProjectsPactTest {

  static final GoldenMasters PROJECTS = GoldenMasters.of("qits-projects-goservice", "qits-projects");

  static final String STATE = "two projects exist";

  static final GoldenInteraction LISTING =
      GoldenInteraction.of(
              Trigger.of(
                  "call", "call", "MirrorNode: the listing, at start-up and on every stream reconnect"),
              STATE,
              "listProjects")
          .consumes("entries[].project.id", "entries[].project.slug")
          .anyLength("entries");

  static final ConsumerPact PACT = ConsumerPact.of(GithostPactTest.CONSUMER, PROJECTS, LISTING);

  @Test
  void theProjectsAreReadWithTheirIdAndSlug() {
    PACT.run(
        LISTING,
        (url, recorded) -> {
          HttpServer githost = githostWithOneRepository();
          try {
            HttpClient http =
                HttpClient.newBuilder()
                    .proxy(ProxySelector.of(null))
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            Catalog catalog =
                new ProjectsDirectory(
                        http, url, "http://127.0.0.1:" + githost.getAddress().getPort(), () -> "a-token")
                    .list();
            // The mock answers every element as the first recorded one.
            var first = PROJECTS.json(STATE, LISTING.operationId()).path("entries").path(0).path("project");
            Repo repo = new Repo("a-repository", first.path("id").asText(), "one");
            assertEquals(Optional.of(repo), catalog.byAddress(first.path("id").asText(), "one"));
            assertEquals(Optional.of(repo), catalog.byAddress(first.path("slug").asText(), "one"));
          } finally {
            githost.stop(0);
          }
        });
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

  /** The listing asks the githost next; its own pact is {@link GithostPactTest}. */
  private static HttpServer githostWithOneRepository() throws java.io.IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body =
              "{\"entries\":[{\"repository\":{\"id\":\"a-repository\",\"name\":\"one\"}}]}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    return server;
  }
}
