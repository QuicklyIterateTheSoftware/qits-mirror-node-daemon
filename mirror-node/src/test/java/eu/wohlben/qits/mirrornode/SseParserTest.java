package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** qits-platform-access-monorepo's {@code SseParserTest}, case for case, on the port. */
class SseParserTest {

  private static List<SseParser.Event> parse(String... lines) {
    SseParser parser = new SseParser();
    List<SseParser.Event> events = new ArrayList<>();
    for (String line : lines) {
      parser.accept(line).ifPresent(events::add);
    }
    return events;
  }

  private static List<String> data(String... lines) {
    return parse(lines).stream().map(SseParser.Event::data).toList();
  }

  @Test
  void anEventIsItsIdAndData() {
    assertEquals(
        List.of(new SseParser.Event("e-1", null, "{\"name\":\"SCMPublishCommit\"}")),
        parse(": open", "id:e-1", "data:{\"name\":\"SCMPublishCommit\"}", ""));
  }

  @Test
  void commentsAreNoEvents() {
    assertTrue(parse(":open", "", ":keepalive", "", ":", "").isEmpty());
  }

  @Test
  void dataLinesJoinWithANewline() {
    assertEquals(List.of("{\n  \"a\": 1\n}"), data("data: {", "data:   \"a\": 1", "data:}", ""));
  }

  @Test
  void oneSpaceAfterTheColonIsNotPartOfTheValue() {
    assertEquals(List.of("x"), data("data: x", ""));
    assertEquals(List.of(" x"), data("data:  x", ""));
    assertEquals(List.of(""), data("data", ""));
  }

  @Test
  void theIdCarriesOverAndTheTypeDoesNot() {
    assertEquals(
        List.of(new SseParser.Event("1", "special", "a"), new SseParser.Event("1", null, "b")),
        parse("id: 1", "event: special", "retry: 5000", "data: a", "", "data: b", ""));
  }

  @Test
  void anEventWithoutItsEmptyLineIsDropped() {
    assertTrue(parse("id: 1", "data: cut off").isEmpty());
  }
}
