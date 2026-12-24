package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ProjectsDirectory} against a local server: the projects from qits-projects, each project's
 * repositories from the githost (qits-3387), the bearer on both, and every failure as an exception
 * so no partial listing is answered. The githost's own recording of the read is {@link
 * GithostPactTest}.
 */
class ProjectsDirectoryTest {

  static final String PROJECT = "00000000-0000-4000-8000-000000000001";
  static final String OTHER = "00000000-0000-4000-8000-000000000002";
  static final String SLUG = "contract";

  record Answer(int status, String body) {}

  HttpServer server;
  final List<String> requests = new CopyOnWriteArrayList<>();
  final Map<String, Answer> answers = new ConcurrentHashMap<>();
  final Map<String, List<Answer>> sequences = new ConcurrentHashMap<>();
  final AtomicInteger invalidated = new AtomicInteger();

  final TokenSource bearer =
      new TokenSource() {
        @Override
        public String token() {
          return "token-" + invalidated.get();
        }

        @Override
        public void invalidate() {
          invalidated.incrementAndGet();
        }
      };

  final HttpClient http =
      HttpClient.newBuilder()
          .proxy(ProxySelector.of(null))
          .connectTimeout(Duration.ofSeconds(5))
          .build();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getRawPath();
          requests.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
          List<Answer> queue = sequences.get(path);
          Answer answer =
              queue != null && !queue.isEmpty()
                  ? queue.removeFirst()
                  : answers.getOrDefault(path, new Answer(404, "{}"));
          byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  String origin() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  ProjectsDirectory directory() {
    return new ProjectsDirectory(http, origin(), origin(), bearer);
  }

  void answer(String path, int status, String body) {
    answers.put(path, new Answer(status, body));
  }

  static String repositoriesPath(String project) {
    return "/githost/api/projects/" + project + "/repositories";
  }

  static String project(String id, String slug) {
    return "{\"project\":{\"id\":\"" + id + "\",\"slug\":" + (slug == null ? "null" : "\"" + slug + "\"")
        + "}}";
  }

  static String row(String id, String projectSlug, String name) {
    return "{\"repository\":{\"id\":\"" + id + "\""
        + ",\"projectSlug\":" + (projectSlug == null ? "null" : "\"" + projectSlug + "\"")
        + ",\"name\":" + (name == null ? "null" : "\"" + name + "\"")
        + "},\"declared\":true}";
  }

  void oneProject() {
    answer("/projects/api/projects", 200, "{\"entries\":[" + project(PROJECT, SLUG) + "]}");
  }

  // --- found ------------------------------------------------------------------------------------

  @Test
  void everyRowOfEveryProjectIsReadFromTheGithostWithTheBearer() throws Exception {
    answer(
        "/projects/api/projects",
        200,
        "{\"entries\":[" + project(PROJECT, "contract") + "," + project(OTHER, null) + "]}");
    answer(
        repositoriesPath(SLUG),
        200,
        "{\"repositories\":[],\"entries\":[" + row("r-1", SLUG, "contract-service") + ","
            // A row without its projectSlug is the listed project's.
            + row("r-2", null, "contract-qits") + "],\"wrapper\":null}");
    answer(repositoriesPath(OTHER), 200, "{\"entries\":[" + row("r-3", null, "other-service") + "]}");

    Catalog catalog = directory().list();

    assertEquals(
        List.of(
            new Repo("r-1", PROJECT, "contract-service"),
            new Repo("r-2", PROJECT, "contract-qits"),
            new Repo("r-3", OTHER, "other-service")),
        catalog.all());
    assertEquals(
        Optional.of(new Repo("r-1", PROJECT, "contract-service")),
        catalog.byAddress("contract", "contract-service"),
        "the slug from qits-projects still addresses the project");
    assertEquals(
        List.of(
            "/projects/api/projects Bearer token-0",
            repositoriesPath(SLUG) + " Bearer token-0",
            repositoriesPath(OTHER) + " Bearer token-0"),
        requests);
  }

  @Test
  void aRowTheMirrorCannotHoldIsSkippedAndTheRestAreKept() throws Exception {
    oneProject();
    answer(
        repositoriesPath(SLUG),
        200,
        "{\"entries\":[" + row("r-1", SLUG, "../escape") + "," + row("r-2", SLUG, null) + ","
            + row("", SLUG, "no-id") + ",{\"declared\":true},\"not an object\","
            + row("r-4", SLUG, "bare.git") + ","
            + row("r-5", SLUG, "kept") + "]}");

    Catalog catalog = directory().list();
    assertEquals(List.of(new Repo("r-5", PROJECT, "kept")), catalog.all());
    assertFalse(
        catalog.removable(PROJECT, "no-id"),
        "a skipped row makes its project's listing partial, so nothing of it is removed");
  }

  @Test
  void aWholeListingMarksWhatItNoLongerNamesRemovable() throws Exception {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[" + row("r-1", SLUG, "kept") + "]}");

    Catalog catalog = directory().list();

    assertFalse(catalog.removable(PROJECT, "kept"));
    assertTrue(catalog.removable(PROJECT, "deleted"));
    assertTrue(catalog.removable(OTHER, "anything"), "a project the whole listing does not name");
  }

  @Test
  void aSkippedProjectRowKeepsEveryProjectTheListingDoesNotName() throws Exception {
    answer(
        "/projects/api/projects",
        200,
        "{\"entries\":[" + project("a/b", "odd") + "," + project(PROJECT, "contract") + "]}");
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[]}");
    answer(repositoriesPath(PROJECT), 200, "{\"entries\":[]}");

    Catalog catalog = directory().list();

    assertTrue(catalog.removable(PROJECT, "deleted"));
    assertFalse(catalog.removable(OTHER, "anything"));
  }

  @Test
  void aProjectIdThatIsNoPathSegmentIsNotAskedFor() throws Exception {
    answer(
        "/projects/api/projects",
        200,
        "{\"entries\":[" + project("a/b", "odd") + "," + project(PROJECT, "../x") + "]}");
    answer(repositoriesPath(PROJECT), 200, "{\"entries\":[]}");

    Catalog catalog = directory().list();

    assertEquals(0, catalog.size());
    assertEquals(2, requests.size(), "the odd id is never put in a path");
    assertEquals(Optional.empty(), catalog.byAddress("../x", "anything"), "an odd slug is not kept");
  }

  // --- joined by the slug (qits-4947) -----------------------------------------------------------

  @Test
  void twoRepositoriesOfOneNameInTwoProjectsAreHeldApart() throws Exception {
    answer(
        "/projects/api/projects",
        200,
        "{\"entries\":[" + project(PROJECT, SLUG) + "," + project(OTHER, "other") + "]}");
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[" + row("r-1", SLUG, "service") + "]}");
    answer(repositoriesPath("other"), 200, "{\"entries\":[" + row("r-2", "other", "service") + "]}");

    Catalog catalog = directory().list();

    Repo one = new Repo("r-1", PROJECT, "service");
    Repo two = new Repo("r-2", OTHER, "service");
    assertEquals(List.of(one, two), catalog.all());
    assertEquals(Optional.of(one), catalog.byAddress(SLUG, "service"));
    assertEquals(Optional.of(one), catalog.byAddress(PROJECT, "service"));
    assertEquals(Optional.of(two), catalog.byAddress("other", "service"));
    assertEquals(Optional.of(two), catalog.byAddress(OTHER, "service"));
    assertEquals(PROJECT + "/service.git", one.relativePath(), "the directory on disk stays the id's");
  }

  @Test
  void aRowWithoutASlugIsHeldUnderTheProjectAskedFor() throws Exception {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[" + row("r-1", null, "service") + "]}");

    Catalog catalog = directory().list();

    assertEquals(
        Optional.of(new Repo("r-1", PROJECT, "service")), catalog.byAddress(SLUG, "service"));
    assertFalse(catalog.removable(PROJECT, "service"));
  }

  @Test
  void aRowOfAProjectTheMirrorDoesNotKnowIsHeldUnderTheProjectAskedFor() throws Exception {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[" + row("r-1", "nobody", "service") + "]}");

    Catalog catalog = directory().list();

    assertEquals(List.of(new Repo("r-1", PROJECT, "service")), catalog.all());
    assertEquals(Optional.empty(), catalog.byAddress("nobody", "service"));
  }

  @Test
  void aSlugTheGithostDoesNotHoldCostsNoRepository() throws Exception {
    // The githost answers 200 and no rows for a project segment it does not know.
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[]}");
    answer(repositoriesPath(PROJECT), 200, "{\"entries\":[" + row("r-1", null, "service") + "]}");

    Catalog catalog = directory().list();

    assertEquals(
        Optional.of(new Repo("r-1", PROJECT, "service")), catalog.byAddress(SLUG, "service"));
    assertFalse(catalog.removable(PROJECT, "service"), "its mirror stays");
  }

  @Test
  void aSlugAnsweredEmptyAndAnIdThatFailsFailTheListing() {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"entries\":[]}");
    answer(repositoriesPath(PROJECT), 503, "down");

    assertThrows(IOException.class, () -> directory().list());
  }

  @Test
  void theGithostsPreviousRecordingReadsAsItsPresentOne() throws Exception {
    // Before qits-4945 the githost recorded the listing asked for by the id only; the rows are the
    // same, and its door already took the slug.
    String previous =
        GithostPactTest.GITHOST.json("a project with a wrapper repository", "listProjectRepositoryRecords").toString();
    String present =
        GithostPactTest.GITHOST.json(GithostPactTest.STATE, "listProjectRepositoryRecords").toString();
    oneProject();
    answer(repositoriesPath(SLUG), 200, previous);
    List<Repo> before = directory().list().all();
    answer(repositoriesPath(SLUG), 200, present);

    assertEquals(
        List.of("contract-old-service", "contract-qits", "qits-ci-service"),
        before.stream().map(Repo::name).toList());
    assertEquals(before, directory().list().all());
  }

  // --- empty ------------------------------------------------------------------------------------

  @Test
  void noProjectsIsAnEmptyCatalogAndTheGithostIsNotAsked() throws Exception {
    answer("/projects/api/projects", 200, "{\"entries\":[]}");

    assertEquals(0, directory().list().size());
    assertEquals(List.of("/projects/api/projects Bearer token-0"), requests);
  }

  @Test
  void aProjectWithNoRepositoriesAddsNone() throws Exception {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"repositories\":[],\"entries\":[],\"wrapper\":null}");
    answer(repositoriesPath(PROJECT), 200, "{\"repositories\":[],\"entries\":[],\"wrapper\":null}");

    Catalog catalog = directory().list();

    assertEquals(List.of(), catalog.all());
    assertTrue(catalog.removable(PROJECT, "deleted"), "both answers are whole");
  }

  // --- failures: no partial listing -------------------------------------------------------------

  @Test
  void aGithostThatIsDownFailsTheListing() throws IOException {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    oneProject();
    ProjectsDirectory directory =
        new ProjectsDirectory(http, origin(), "http://127.0.0.1:" + closed, bearer);

    assertThrows(IOException.class, directory::list);
  }

  @Test
  void anErrorStatusFromTheGithostFailsTheListing() {
    oneProject();
    answer(repositoriesPath(SLUG), 503, "down");

    IOException e = assertThrows(IOException.class, () -> directory().list());
    assertEquals(origin() + repositoriesPath(SLUG) + " answered 503", e.getMessage());
  }

  @Test
  void anUnknownProjectAtTheGithostFailsTheListing() {
    oneProject();

    IOException e = assertThrows(IOException.class, () -> directory().list());
    assertTrue(e.getMessage().endsWith(" answered 404"), e.getMessage());
  }

  @Test
  void aRefusedTokenIsMintedAgainOnceAndThenBelieved() throws Exception {
    oneProject();
    sequences.put(
        repositoriesPath(SLUG),
        new java.util.ArrayList<>(
            List.of(new Answer(401, "{}"), new Answer(200, "{\"entries\":[" + row("r-1", SLUG, "a") + "]}"))));

    assertEquals(1, directory().list().size());
    assertEquals(1, invalidated.get());
    assertEquals(repositoriesPath(SLUG) + " Bearer token-1", requests.getLast());

    answer(repositoriesPath(SLUG), 401, "{}");
    IOException e = assertThrows(IOException.class, () -> directory().list());
    assertTrue(e.getMessage().endsWith(" answered 401"), e.getMessage());
  }

  @Test
  void anAnswerThatIsNotJsonFailsTheListing() {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "not json");

    IOException e = assertThrows(IOException.class, () -> directory().list());
    assertTrue(e.getMessage().endsWith("answered something that is not a JSON object"), e.getMessage());
  }

  @Test
  void anAnswerWithoutEntriesFailsTheListing() {
    oneProject();
    answer(repositoriesPath(SLUG), 200, "{\"repositories\":[]}");

    IOException e = assertThrows(IOException.class, () -> directory().list());
    assertEquals("the answer carries no entries array", e.getMessage());
  }

  @Test
  void aProjectListingThatFailsAsksTheGithostNothing() {
    answer("/projects/api/projects", 500, "{}");

    assertThrows(IOException.class, () -> directory().list());
    assertEquals(1, requests.size());
  }
}
