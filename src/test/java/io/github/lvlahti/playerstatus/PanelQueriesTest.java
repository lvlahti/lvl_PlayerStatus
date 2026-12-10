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

    @Test
    void comparesOreVariantsAndBreakdownsAcrossPlayers() throws Exception {
        UUID alex = UUID.randomUUID(), sam = UUID.randomUUID(), untracked = UUID.randomUUID();
        try (var store = store()) {
            store.identify(alex, "Alex");
            store.identify(sam, "Sam");
            store.add(alex, "mine:iron_ore", 3);
            store.add(alex, "mine:deepslate_iron_ore", 4);
            store.add(sam, "mine:deepslate_iron_ore", 12);
            store.add(sam, "blockplace:stone", 5);
            store.add(sam, "minheight", -32);
            store.add(alex, "@chunkvisited:world:0:1", 1);
            var input = JsonParser.parseString("""
                    {"players":["%s","%s","%s"],"metrics":["ore/iron","blockplace:stone","minheight","chunkvisited","moneyearned","kill"]}
                    """.formatted(alex, sam, untracked)).getAsJsonObject();
            var data = store.compare(PanelQueries.comparison(input, DATE, DATE, Set.of("kill"))).get().getAsJsonObject("values");
            var first = data.getAsJsonObject(alex.toString());
            var second = data.getAsJsonObject(sam.toString());
            assertEquals(7, first.get("ore/iron").getAsInt());
            assertEquals(12, second.get("ore/iron").getAsInt());
            assertEquals(0, first.get("blockplace:stone").getAsInt());
            assertEquals(5, second.get("blockplace:stone").getAsInt());
            assertEquals(-32, second.get("minheight").getAsInt());
            assertEquals(1, first.get("chunkvisited").getAsInt());
            assertFalse(first.has("kill"));
            assertFalse(first.has("moneyearned"));
            assertFalse(data.has(untracked.toString()));
        }
    }

    @Test
    void persistsCleanupScheduleAndDeletesOnlyRequestedHistory() throws Exception {
        UUID alex = UUID.randomUUID(), sam = UUID.randomUUID();
        var path = temp.resolve("cleanup.db");
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        try (var store = new StatsStore(path, 60, Logger.getAnonymousLogger(), clock)) {
            store.auditPolicy(90, 30).get();
            store.identify(alex, "Alex");
            store.identify(sam, "Sam");
            store.add(alex, "tntplace", 2);
            for (UUID id : Set.of(alex, sam)) {
                store.audit(new StatsStore.Audit(id, NOW.toEpochMilli(), "tntplace", "world", "world", 0, 0, 0, ""));
                store.audit(new StatsStore.Audit(id, NOW.minusSeconds(31L * 86400).toEpochMilli(),
                        "tntplace", "world", "world", 1, 0, 0, ""));
            }
            assertEquals(2, store.cleanupAudit(null, Set.of(alex.toString())).get().get("deleted").getAsInt());
            assertEquals(2, store.queryAudit("Sam", "tntplace", 10, Long.MAX_VALUE).get().events().size());
            assertEquals(2, store.query("Alex", DATE, DATE).get().values().get("tntplace"));
        }
        try (var store = new StatsStore(path, 60, Logger.getAnonymousLogger(), clock)) {
            var policy = store.auditPolicy(null, null).get();
            assertEquals(90, policy.get("intervalDays").getAsInt());
            assertEquals(NOW.toEpochMilli(), policy.get("lastCleanup").getAsLong());
            assertEquals(1, store.cleanupAudit(30, Set.of()).get().get("deleted").getAsInt());
            assertEquals(1, store.queryAudit("Sam", "tntplace", 10, Long.MAX_VALUE).get().events().size());
        }
        var futureClock = Clock.offset(clock, java.time.Duration.ofDays(90));
        try (var store = new StatsStore(path, 60, Logger.getAnonymousLogger(), futureClock)) {
            assertTrue(store.queryAudit("Sam", "tntplace", 10, Long.MAX_VALUE).get().events().isEmpty());
            assertEquals(2, store.query("Alex", DATE, DATE).get().values().get("tntplace"));
        }
    }

    @Test
    void deletesOneAuditTypeForSelectedPlayersOrEveryoneWithoutChangingKills() throws Exception {
        UUID alex = UUID.randomUUID(), sam = UUID.randomUUID();
        try (var store = store()) {
            for (UUID id : Set.of(alex, sam)) {
                store.identify(id, id.toString());
                store.add(id, "kill", 1);
                for (String type : Set.of("kill", "tntplace")) {
                    store.audit(new StatsStore.Audit(id, NOW.toEpochMilli(), type, "world", "world", 0, 0, 0, ""));
                }
            }
            assertThrows(IllegalArgumentException.class, () -> store.deleteAudit(Set.of(), true, ""));
            assertEquals(1, store.deleteAudit(Set.of(alex.toString()), false, "kill").get().get("deleted").getAsInt());
            assertEquals(1, store.deleteAudit(Set.of(), true, "kill").get().get("deleted").getAsInt());
            for (UUID id : Set.of(alex, sam)) {
                assertEquals(1, store.query(id.toString(), DATE, DATE).get().values().get("kill"));
                assertEquals(1, store.queryAudit(id.toString(), "tntplace", 10, Long.MAX_VALUE).get().events().size());
                assertTrue(store.queryAudit(id.toString(), "kill", 10, Long.MAX_VALUE).get().events().isEmpty());
            }
        }
    }

    @Test
    void mapAuditFiltersWorldViewportLastDayAndEventType() throws Exception {
        UUID player = UUID.randomUUID();
        String world = UUID.randomUUID().toString();
        try (var store = store()) {
            store.identify(player, "Alex");
            store.audit(new StatsStore.Audit(player, NOW.toEpochMilli(), "tntplace", world, "world", -3, 60, 8, "wanted"));
            store.audit(new StatsStore.Audit(player, NOW.toEpochMilli(), "tntplace", world, "world", 45, 60, 8, "far"));
            store.audit(new StatsStore.Audit(player, NOW.toEpochMilli(), "kill", world, "world", -3, 60, 8, "other type"));
            store.audit(new StatsStore.Audit(player, NOW.minusSeconds(86_401).toEpochMilli(), "tntplace",
                    world, "world", -3, 60, 8, "old"));
            var input = JsonParser.parseString("""
                    {"world":"%s","minX":-10,"maxX":10,"minZ":0,"maxZ":10,"metric":"tntplace"}
                    """.formatted(world)).getAsJsonObject();
            var result = store.mapAudit(PanelQueries.mapAudit(input, Metrics.AUDIT)).get().getAsJsonArray("events");
            assertEquals(1, result.size());
            var event = result.get(0).getAsJsonObject();
            assertEquals("wanted", event.get("detail").getAsString());
            assertEquals("Alex", event.get("player").getAsString());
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
