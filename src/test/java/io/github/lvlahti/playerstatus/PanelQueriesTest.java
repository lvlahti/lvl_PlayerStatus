package io.github.lvlahti.playerstatus;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class PanelQueriesTest {
    private static final Instant NOW = Instant.parse("2026-12-06T15:00:00Z");
    private static final LocalDate DATE = LocalDate.of(2026, 12, 6);
    @TempDir Path temp;

    @Test
    void summaryQueriesOnlyRequestedCountersAndKeepsMissingMeasurementsAbsent() throws Exception {
        UUID id = UUID.randomUUID();
        try (var store = store()) {
            store.identify(id, "Alex");
            store.add(id, "kill", 4);
            store.add(id, "death", 2);
            store.add(id, "playtime_ms", 125_000);
            store.add(id, "@chunkvisited:world:0:1", 1);
            store.add(id, "blockplace:stone", 7);
            var data = query(store, """
                    {"action":"summary","player":"Alex","metrics":["kd","maxheight","chunkvisited","moneyearned","mobkill","playtime_ms"]}
                    """).getAsJsonObject("stats");
            assertEquals(2.0, data.get("kd").getAsDouble());
            assertEquals(1, data.get("chunkvisited").getAsInt());
            assertEquals(0, data.get("mobkill").getAsInt());
            assertFalse(data.has("maxheight"));
            assertFalse(data.has("moneyearned"));
            assertFalse(data.has("kill"));
            assertFalse(data.has("blockplace:stone"));
            var page = query(store, """
                    {"action":"details","player":"Alex","metric":"blockplace","search":"STONE"}
                    """).getAsJsonArray("rows");
            assertEquals("stone", page.get(0).getAsJsonObject().get("key").getAsString());
            assertEquals(7, page.get(0).getAsJsonObject().get("value").getAsInt());
            assertEquals(125_000, query(store, """
                    {"action":"series","player":"Alex"}
                    """).getAsJsonArray("series").get(0).getAsJsonObject().get("playtime_ms").getAsLong());
        }
    }

    @Test
    void combinedAuditUsesStableCursorForEventsAtTheSameMillisecond() throws Exception {
        UUID id = UUID.randomUUID();
        try (var store = store()) {
            store.identify(id, "Alex");
            for (String event : new String[]{"tntplace", "chestopen", "flintuse"}) {
                store.audit(new StatsStore.Audit(id, NOW.toEpochMilli(), event, "world", "world", 1, 2, 3, ""));
            }
            String request = """
                    {"action":"audit","player":"Alex","metrics":["tntplace","chestopen","flintuse"],"limit":1}
                    """;
            var input = JsonParser.parseString(request).getAsJsonObject();
            var first = query(store, input);
            assertEquals("flintuse", first.getAsJsonArray("events").get(0).getAsJsonObject().get("metric").getAsString());
            input.add("before", first.get("before"));
            input.add("beforeId", first.get("beforeId"));
            assertEquals("chestopen", query(store, input).getAsJsonArray("events").get(0).getAsJsonObject().get("metric").getAsString());
        }
    }

    private StatsStore store() throws Exception {
        return new StatsStore(temp.resolve("stats.db"), 30, Logger.getAnonymousLogger(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static JsonObject query(StatsStore store, String request) throws Exception {
        return query(store, JsonParser.parseString(request).getAsJsonObject());
    }

    private static JsonObject query(StatsStore store, JsonObject request) throws Exception {
        return store.panelQuery(PanelQueries.request(request, DATE, DATE, Set.of(), Metrics.AUDIT)).get();
    }
}
