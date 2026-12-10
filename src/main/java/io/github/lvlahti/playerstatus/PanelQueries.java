package io.github.lvlahti.playerstatus;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class PanelQueries {
    private static final Set<String> MAX = Set.of("killstreak", "longest_session_ms", "survivalstreak",
            "maxheight", "maxdistance", "longestflight", "maxbalance");
    private static final Set<String> EXTREMA = Set.of("minheight", "maxheight", "maxdistance", "longestflight");
    private static final Set<String> UNIQUE = Set.of("chunkvisited", "biomediscovered");
    private static final Set<String> PROVIDER = Set.of("brew", "moneyearned", "moneyspent", "transactions", "maxbalance");
    private static final Set<String> ACTIONS = Set.of("summary", "details", "audit", "series");

    private PanelQueries() {}

    static Request request(JsonObject input, LocalDate from, LocalDate to, Set<String> disabled, Set<String> auditMetrics) {
        String player = string(input, "player", "", 36);
        if (!player.matches("[a-zA-Z0-9_]{1,16}|[a-fA-F0-9-]{36}")) throw new IllegalArgumentException("Invalid player");
        if (player.length() == 36) player = UUID.fromString(player).toString();
        String action = string(input, "action", "", 16);
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("Invalid panel action");
        String metric = string(input, "metric", "", 32);
        if (action.equals("details") && !Metrics.KEYS.contains(metric)) throw new IllegalArgumentException("Unknown metric");
        var metrics = new LinkedHashSet<String>();
        if (input.has("metrics")) {
            for (var entry : input.getAsJsonArray("metrics")) {
                if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Invalid metric");
                metrics.add(entry.getAsString());
                if (metrics.size() > 40 || !Metrics.KEYS.contains(entry.getAsString())) throw new IllegalArgumentException("Unknown or too many metrics");
            }
        }
        if (action.equals("audit")) {
            if (!metric.isEmpty()) metrics.retainAll(Set.of(metric));
            metrics.retainAll(auditMetrics);
        }
        String sort = string(input, "sort", "newest", 10);
        int limit = Math.clamp(integer(input, "limit", 30), 1, 50);
        int offset = Math.clamp(integer(input, "offset", 0), 0, 100_000);
        long start = sort.equals("oldest") ? Long.MIN_VALUE : Long.MAX_VALUE;
        long before = longValue(input, "before", start);
        long beforeId = longValue(input, "beforeId", start);
        String search = string(input, "search", "", 80);
        return new Request(player, action, metric, Set.copyOf(metrics), from, to, Set.copyOf(disabled), limit, offset,
                before, beforeId, search, sort);
    }

    static String string(JsonObject input, String key, String fallback, int limit) {
        if (!input.has(key)) return fallback;
        var value = input.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Invalid panel field");
        String text = value.getAsString();
        if (text.length() > limit || text.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid panel field");
        return text;
    }

    private static long longValue(JsonObject input, String key, long fallback) {
        if (!input.has(key)) return fallback;
        var value = input.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("Invalid number");
        try {
            return value.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Invalid number", invalid);
        }
    }

    private static int integer(JsonObject input, String key, int fallback) {
        return Math.toIntExact(longValue(input, key, fallback));
    }

    static String placeholders(Set<String> values) {
        return String.join(",", Collections.nCopies(values.size(), "?"));
    }

    static void bind(PreparedStatement statement, int start, Set<String> values) throws SQLException {
        for (String value : values) statement.setString(start++, value);
    }

    static MapAudit mapAudit(JsonObject input, Set<String> auditMetrics) {
        String world = UUID.fromString(string(input, "world", "", 36)).toString();
        int minX = mapCoordinate(input, "minX"), maxX = mapCoordinate(input, "maxX");
        int minZ = mapCoordinate(input, "minZ"), maxZ = mapCoordinate(input, "maxZ");
        String metric = string(input, "metric", "", 32);
        if (minX > maxX || minZ > maxZ || !metric.isEmpty() && !auditMetrics.contains(metric)) {
            throw new IllegalArgumentException("Invalid map audit filter");
        }
        return new MapAudit(world, minX, maxX, minZ, maxZ, metric.isEmpty() ? auditMetrics : Set.of(metric));
    }

    private static int mapCoordinate(JsonObject input, String name) {
        long value = longValue(input, name, Long.MIN_VALUE);
        if (Math.abs(value) > 29_999_984 || value == Long.MIN_VALUE) {
            throw new IllegalArgumentException("Invalid map coordinate");
        }
        return (int) value;
    }

    record MapAudit(String world, int minX, int maxX, int minZ, int maxZ, Set<String> metrics) {
        JsonObject read(Connection db, long now) throws SQLException {
            var result = new JsonObject();
            var events = new JsonArray();
            result.add("events", events);
            if (metrics.isEmpty()) return result;
            String sql = """
                    SELECT a.id,a.time,a.metric,a.world_name,a.x,a.y,a.z,substr(a.detail,1,160),coalesce(p.name,a.uuid)
                    FROM audit a LEFT JOIN players p ON a.uuid=p.uuid
                    WHERE a.world=? AND a.time>=? AND a.x BETWEEN ? AND ? AND a.z BETWEEN ? AND ?
                    AND a.metric IN (%s) ORDER BY a.time DESC,a.id DESC LIMIT 241
                    """.formatted(placeholders(metrics));
            try (var query = db.prepareStatement(sql)) {
                query.setString(1, world);
                query.setLong(2, now - 86_400_000L);
                query.setInt(3, minX);
                query.setInt(4, maxX);
                query.setInt(5, minZ);
                query.setInt(6, maxZ);
                bind(query, 7, metrics);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        if (events.size() == 240) {
                            result.addProperty("more", true);
                            break;
                        }
                        var row = new JsonObject();
                        row.addProperty("id", rows.getLong(1));
                        row.addProperty("time", rows.getLong(2));
                        row.addProperty("metric", rows.getString(3));
                        row.addProperty("world", world);
                        row.addProperty("worldName", rows.getString(4));
                        row.addProperty("x", rows.getInt(5));
                        row.addProperty("y", rows.getInt(6));
                        row.addProperty("z", rows.getInt(7));
                        row.addProperty("detail", rows.getString(8));
                        row.addProperty("player", rows.getString(9));
                        events.add(row);
                    }
                }
            }
            return result;
        }
    }

    private static final Set<String> ORES = Set.of("diamond", "iron", "gold", "copper", "emerald",
            "coal", "redstone", "lapis", "nether_quartz", "ancient_debris");

    static int days(JsonObject input, String field) {
        long value = longValue(input, field, 0);
        if (value < 1 || value > 36500) throw new IllegalArgumentException("Invalid day count");
        return (int) value;
    }

    private static Set<String> strings(JsonObject input, String field, int max) {
        var list = input.get(field);
        if (list == null || !list.isJsonArray() || list.getAsJsonArray().size() > max) {
            throw new IllegalArgumentException("Invalid selection");
        }
        var result = new LinkedHashSet<String>();
        for (var entry : list.getAsJsonArray()) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Invalid selection");
            }
            result.add(entry.getAsString());
        }
        return result;
    }

    static Set<String> players(JsonObject input, boolean allowEmpty) {
        var ids = strings(input, "players", 40);
        if (!allowEmpty && ids.isEmpty()) throw new IllegalArgumentException("Select at least one player");
        for (String id : ids) {
            if (id.length() != 36 || !UUID.fromString(id).toString().equals(id)) {
                throw new IllegalArgumentException("Invalid player UUID");
            }
        }
        return ids;
    }

    static Comparison comparison(JsonObject input, LocalDate from, LocalDate to, Set<String> disabled) {
        var metrics = new LinkedHashSet<>(strings(input, "metrics", 40));
        for (String key : metrics) {
            if (key.startsWith("ore/") && ORES.contains(key.substring(4))) continue;
            if (!key.matches("[a-z0-9_]+(?::[a-z0-9_.:-]{1,64})?") || !Metrics.KEYS.contains(base(key))) {
                throw new IllegalArgumentException("Invalid comparison metric");
            }
        }
        return new Comparison(players(input, true), metrics, from, to, Set.copyOf(disabled));
    }

    private static String base(String key) {
        if (key.startsWith("ore/")) return "mine";
        int detail = key.indexOf(':');
        return detail < 0 ? key : key.substring(0, detail);
    }

    private static List<String> sources(String key) {
        if (key.equals("kd")) return List.of("kill", "death");
        if (key.equals("accuracy")) return List.of("arrowshot", "arrowhit");
        if (!key.startsWith("ore/")) return List.of(key);
        String ore = key.substring(4);
        return switch (ore) {
            case "ancient_debris" -> List.of("mine:ancient_debris");
            case "nether_quartz" -> List.of("mine:nether_quartz_ore");
            case "gold" -> List.of("mine:gold_ore", "mine:deepslate_gold_ore", "mine:nether_gold_ore");
            default -> List.of("mine:" + ore + "_ore", "mine:deepslate_" + ore + "_ore");
        };
    }

    private static long value(JsonObject values, String name) {
        return values.has(name) ? values.get(name).getAsLong() : 0L;
    }

    record Comparison(Set<String> players, Set<String> metrics, LocalDate from, LocalDate to, Set<String> disabled) {
        JsonObject read(Connection db) throws SQLException {
            var results = new JsonObject();
            var response = new JsonObject();
            response.add("values", results);
            if (players.isEmpty()) return response;
            var raw = new java.util.HashMap<String, JsonObject>();
            try (var query = db.prepareStatement("SELECT uuid FROM players WHERE uuid IN (" + placeholders(players) + ")")) {
                bind(query, 1, players);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) raw.put(rows.getString(1), new JsonObject());
                }
            }
            var selected = new LinkedHashSet<String>();
            for (String metric : metrics) {
                if (!disabled.contains(base(metric))) sources(metric).stream()
                        .filter(key -> !disabled.contains(base(key))).forEach(selected::add);
            }
            var unique = new LinkedHashSet<>(selected);
            unique.retainAll(UNIQUE);
            selected.removeAll(unique);
            if (!selected.isEmpty()) {
                aggregate(db, raw, selected, "metric",
                        "CASE WHEN metric='minheight' THEN MIN(value) WHEN metric IN ('" + String.join("','", MAX)
                                + "') THEN MAX(value) ELSE SUM(value) END", "");
            }
            if (!unique.isEmpty()) {
                aggregate(db, raw, unique, "substr(metric,2,instr(metric,':')-2)",
                        "COUNT(DISTINCT metric)", " AND metric GLOB '@*:*'");
            }
            for (var player : raw.entrySet()) {
                var values = new JsonObject();
                results.add(player.getKey(), values);
                for (String key : metrics) {
                    var sources = sources(key);
                    if (disabled.contains(base(key)) || sources.stream().anyMatch(source -> disabled.contains(base(source)))) continue;
                    var counters = player.getValue();
                    if (key.equals("kd")) {
                        values.addProperty(key, value(counters, "kill") / (double) Math.max(1, value(counters, "death")));
                    } else if (key.equals("accuracy")) {
                        long shots = value(counters, "arrowshot");
                        if (shots > 0) values.addProperty(key, 100.0 * value(counters, "arrowhit") / shots);
                    } else if (key.startsWith("ore/")) {
                        values.addProperty(key, sources.stream().mapToLong(source -> value(counters, source)).sum());
                    } else if (counters.has(key)) {
                        values.add(key, counters.get(key));
                    } else if (!PROVIDER.contains(base(key)) && !EXTREMA.contains(key)) {
                        values.addProperty(key, 0);
                    }
                }
            }
            return response;
        }

        private void aggregate(Connection db, java.util.Map<String, JsonObject> raw, Set<String> keys,
                               String group, String aggregate, String condition) throws SQLException {
            try (var query = db.prepareStatement("SELECT uuid," + group + "," + aggregate + " FROM stats WHERE day BETWEEN ? AND ?"
                    + " AND uuid IN (" + placeholders(players) + ")" + condition
                    + " AND " + group + " IN (" + placeholders(keys) + ") GROUP BY 1,2")) {
                query.setString(1, from.toString());
                query.setString(2, to.toString());
                bind(query, 3, players);
                bind(query, 3 + players.size(), keys);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        var values = raw.get(rows.getString(1));
                        if (values != null) values.addProperty(rows.getString(2), rows.getLong(3));
                    }
                }
            }
        }
    }

    record Request(String player, String action, String metric, Set<String> metrics, LocalDate from, LocalDate to,
                   Set<String> disabled, int limit, int offset, long before, long beforeId, String search, String sort) {

        JsonObject read(Connection db, long now) throws SQLException {
            var result = new JsonObject();
            result.addProperty("asOf", now);
            boolean byId = player.length() == 36;
            try (var query = db.prepareStatement(byId ? "SELECT uuid,name FROM players WHERE uuid=?"
                    : "SELECT uuid,name FROM players WHERE name=? COLLATE NOCASE ORDER BY seen DESC LIMIT 2")) {
                query.setString(1, player);
                try (var row = query.executeQuery()) {
                    if (!row.next()) {
                        result.addProperty("found", false);
                        return result;
                    }
                    String uuid = row.getString(1);
                    String name = row.getString(2);
                    if (!byId && row.next()) {
                        result.addProperty("ambiguous", true);
                        result.addProperty("found", false);
                        return result;
                    }
                    result.addProperty("found", true);
                    result.addProperty("uuid", uuid);
                    result.addProperty("name", name);
                    switch (action) {
                        case "summary" -> {
                            result.add("stats", summary(db, uuid));
                            if (metrics.contains("mine") && !disabled.contains("mine")) result.add("ores", ores(db, uuid));
                        }
                        case "details" -> details(db, uuid, result);
                        case "series" -> series(db, uuid, result);
                        case "audit" -> audit(db, uuid, result);
                        default -> throw new IllegalStateException("Unknown view");
                    }
                }
            }
            return result;
        }

        private JsonObject summary(Connection db, String uuid) throws SQLException {
            return new Comparison(Set.of(uuid), metrics, from, to, disabled).read(db)
                    .getAsJsonObject("values").getAsJsonObject(uuid);
        }

        private JsonObject ores(Connection db, String uuid) throws SQLException {
            var ores = new JsonObject();
            try (var query = db.prepareStatement("SELECT substr(metric,6),SUM(value) FROM stats"
                    + " WHERE uuid=? AND day BETWEEN ? AND ? AND metric>='mine:' AND metric<'mine;' GROUP BY metric")) {
                period(query, uuid);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) ores.addProperty(rows.getString(1), rows.getLong(2));
                }
            }
            return ores;
        }

        private void period(PreparedStatement query, String uuid) throws SQLException {
            query.setString(1, uuid);
            query.setString(2, from.toString());
            query.setString(3, to.toString());
        }

        private void details(Connection db, String uuid, JsonObject result) throws SQLException {
            var rows = new JsonArray();
            result.add("rows", rows);
            if (disabled.contains(metric)) return;
            String order = switch (sort) {
                case "name" -> "detail";
                case "ascending" -> "total, detail";
                default -> "total DESC, detail";
            };
            boolean more = false;
            try (var query = db.prepareStatement("SELECT substr(metric,?) AS detail,SUM(value) AS total FROM stats"
                    + " WHERE uuid=? AND day BETWEEN ? AND ? AND metric>=? AND metric<?"
                    + " AND instr(lower(substr(metric,?)),lower(?))>0 GROUP BY detail ORDER BY " + order + " LIMIT ? OFFSET ?")) {
                int start = metric.length() + 2;
                query.setInt(1, start);
                query.setString(2, uuid);
                query.setString(3, from.toString());
                query.setString(4, to.toString());
                query.setString(5, metric + ":");
                query.setString(6, metric + ";");
                query.setInt(7, start);
                query.setString(8, search);
                query.setInt(9, limit + 1);
                query.setInt(10, offset);
                try (var found = query.executeQuery()) {
                    while (found.next()) {
                        if (rows.size() == limit) { more = true; break; }
                        var row = new JsonObject();
                        row.addProperty("key", found.getString(1));
                        row.addProperty("value", found.getLong(2));
                        rows.add(row);
                    }
                }
            }
            result.addProperty("more", more);
        }

        private void series(Connection db, String uuid, JsonObject result) throws SQLException {
            var rows = new JsonArray();
            result.add("series", rows);
            String group = switch (sort) {
                case "week" -> "date(day,'weekday 0','-6 days')";
                case "month" -> "substr(day,1,7)";
                default -> "day";
            };
            var counters = new LinkedHashSet<>(List.of("playtime_ms", "active_ms", "afk_ms"));
            counters.removeAll(disabled);
            if (counters.isEmpty()) return;
            var groups = new java.util.LinkedHashMap<String, JsonObject>();
            try (var query = db.prepareStatement("SELECT " + group + " AS bucket,metric,SUM(value)"
                    + " FROM stats WHERE uuid=? AND day BETWEEN ? AND ? AND metric IN (" + placeholders(counters)
                    + ") GROUP BY bucket,metric ORDER BY bucket DESC,metric LIMIT 120")) {
                period(query, uuid);
                bind(query, 4, counters);
                try (var found = query.executeQuery()) {
                    while (found.next()) {
                        var row = groups.computeIfAbsent(found.getString(1), key -> {
                            var value = new JsonObject();
                            value.addProperty("date", key);
                            return value;
                        });
                        row.addProperty(found.getString(2), found.getLong(3));
                    }
                }
            }
            var ordered = new ArrayList<>(groups.values());
            Collections.reverse(ordered);
            ordered.forEach(rows::add);
        }

        private void audit(Connection db, String uuid, JsonObject result) throws SQLException {
            var events = new JsonArray();
            result.add("events", events);
            if (metrics.isEmpty()) {
                result.addProperty("disabled", true);
                return;
            }
            long since = from.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            long until = to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            boolean oldest = sort.equals("oldest");
            try (var query = db.prepareStatement("SELECT id,time,metric,world,world_name,x,y,z,detail FROM audit"
                    + " WHERE uuid=? AND time>=? AND time<? AND (time,id)" + (oldest ? ">" : "<") + "(?,?) AND metric IN ("
                    + placeholders(metrics) + ") AND instr(lower(metric||' '||world_name||' '||detail), lower(?))>0"
                    + (oldest ? " ORDER BY time,id" : " ORDER BY time DESC,id DESC") + " LIMIT ?")) {
                query.setString(1, uuid);
                query.setLong(2, since);
                query.setLong(3, until);
                query.setLong(4, before);
                query.setLong(5, beforeId);
                bind(query, 6, metrics);
                query.setString(6 + metrics.size(), search);
                query.setInt(7 + metrics.size(), limit + 1);
                long timestamp = 0, id = 0;
                try (var found = query.executeQuery()) {
                    while (found.next()) {
                        if (events.size() == limit) {
                            result.addProperty("before", timestamp);
                            result.addProperty("beforeId", id);
                            break;
                        }
                        id = found.getLong(1);
                        timestamp = found.getLong(2);
                        var event = new JsonObject();
                        event.addProperty("time", timestamp);
                        event.addProperty("metric", found.getString(3));
                        event.addProperty("world", found.getString(4));
                        event.addProperty("worldName", found.getString(5));
                        event.addProperty("x", found.getInt(6));
                        event.addProperty("y", found.getInt(7));
                        event.addProperty("z", found.getInt(8));
                        event.addProperty("detail", found.getString(9));
                        events.add(event);
                    }
                }
            }
        }
    }
}
