package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import ru.nomute.server.service.FavoriteJournal;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class FavoriteJournalTests {
    private static final ObjectMapper JSON = new ObjectMapper();

    static JsonNode fixture(String name) throws Exception {
        try (var in = FavoriteJournalTests.class.getResourceAsStream("/medialib/" + name + ".json")) {
            assertNotNull(in);
            return JSON.readTree(in);
        }
    }

    @Test
    void causalGraphsAliasesMetadataAndFutureEventsMatchHubGoldenVectors() throws Exception {
        for (JsonNode c : fixture("journal")) {
            ArrayNode actual = FavoriteJournal.fold(c.path("events"), c.path("subjects"), LocalDateTime.parse(c.path("now").asText()));
            var sorted = new ArrayList<JsonNode>();
            actual.forEach(sorted::add);
            sorted.sort(Comparator.comparing((JsonNode st) -> st.path("target_type").asText()).thenComparing(st -> st.path("key").asText()));
            assertEquals(c.path("expected"), JSON.valueToTree(sorted), c.path("name").asText());
            var reversed = JSON.createArrayNode();
            var rows = new ArrayList<JsonNode>();
            c.path("events").forEach(rows::add);
            rows.reversed().forEach(reversed::add);
            assertEquals(actual, FavoriteJournal.fold(reversed, c.path("subjects"), LocalDateTime.parse(c.path("now").asText())));
        }
    }

    @Test
    void longCompensationChainsAndCyclesNeverUseTheCallStack() {
        var events = JSON.createArrayNode();
        for (int i = 0; i < 12000; i++) {
            var event = events.addObject();
            event.put("user_id", 1).put("event_id", "event-" + i).put("id", i).put("kind", "like")
                    .put("ref", "dz:1").put("ts", "2026-10-26T12:00:00").put("received_at", "2026-10-26T12:00:00");
            if (i > 0) event.put("reverts_event_id", "event-" + (i - 1));
        }
        var states = FavoriteJournal.fold(events, JSON.createArrayNode(), null);
        assertEquals(1, states.size());
        assertFalse(states.path(0).path("liked").asBoolean());
        ((com.fasterxml.jackson.databind.node.ObjectNode) events.get(0)).put("reverts_event_id", "event-11999");
        assertTrue(FavoriteJournal.fold(events, JSON.createArrayNode(), null).isEmpty());
    }
}
