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

    private static String string(JsonObject input, String key, String fallback, int limit) {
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

    private static String placeholders(Set<String> values) {
        return String.join(",", Collections.nCopies(values.size(), "?"));
    }

    private static void bind(PreparedStatement statement, int start, Set<String> values) throws SQLException {
        for (String value : values) statement.setString(start++, value);
    }

    record Request(String player, String action, String metric, Set<String> metrics, LocalDate from, LocalDate to,
                   Set<String> disabled, int limit, int offset, long before, long beforeId, String search, String sort) {

        JsonObject read(Connection db, long now, int retentionDays) throws SQLException {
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
                        case "audit" -> audit(db, uuid, now, retentionDays, result);
                        default -> throw new IllegalStateException("Unknown view");
                    }
                }
            }
            return result;
        }

        private JsonObject summary(Connection db, String uuid) throws SQLException {
            var values = new JsonObject();
            var selected = new LinkedHashSet<>(metrics);
            if (selected.remove("kd")) selected.addAll(List.of("kill", "death"));
            if (selected.remove("accuracy")) selected.addAll(List.of("arrowshot", "arrowhit"));
            selected.removeAll(disabled);
            var unique = new LinkedHashSet<>(selected);
            unique.retainAll(UNIQUE);
            selected.removeAll(UNIQUE);
            if (!selected.isEmpty()) {
                String aggregate = "CASE WHEN metric='minheight' THEN MIN(value) WHEN metric IN ("
                        + "'" + String.join("','", MAX) + "') THEN MAX(value) ELSE SUM(value) END";
                try (var query = db.prepareStatement("SELECT metric," + aggregate + " FROM stats"
                        + " WHERE uuid=? AND day BETWEEN ? AND ? AND metric IN (" + placeholders(selected) + ") GROUP BY metric")) {
                    period(query, uuid);
                    bind(query, 4, selected);
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) values.addProperty(rows.getString(1), rows.getLong(2));
                    }
                }
            }
            if (!unique.isEmpty()) {
                try (var query = db.prepareStatement("SELECT substr(metric,2,instr(metric,':')-2) AS base, COUNT(DISTINCT metric)"
                        + " FROM stats WHERE uuid=? AND day BETWEEN ? AND ? AND metric GLOB '@*:*'"
                        + " AND substr(metric,2,instr(metric,':')-2) IN (" + placeholders(unique) + ") GROUP BY base")) {
                    period(query, uuid);
                    bind(query, 4, unique);
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) values.addProperty(rows.getString(1), rows.getLong(2));
                    }
                }
            }
            for (String key : metrics) {
                if (!values.has(key) && !disabled.contains(key) && !PROVIDER.contains(key)
                        && !EXTREMA.contains(key) && !Set.of("kd", "accuracy").contains(key)) values.addProperty(key, 0);
            }
            if (metrics.contains("kd") && !disabled.contains("kd") && !disabled.contains("kill") && !disabled.contains("death")) {
                values.addProperty("kd", value(values, "kill") / (double) Math.max(1, value(values, "death")));
            }
            if (metrics.contains("accuracy") && !disabled.contains("accuracy") && !disabled.contains("arrowshot")
                    && !disabled.contains("arrowhit") && value(values, "arrowshot") > 0) {
                values.addProperty("accuracy", 100.0 * value(values, "arrowhit") / value(values, "arrowshot"));
            }
            values.keySet().retainAll(metrics);
            return values;
        }

        private static long value(JsonObject values, String name) {
            return values.has(name) ? values.get(name).getAsLong() : 0L;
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

        private void audit(Connection db, String uuid, long now, int retentionDays, JsonObject result) throws SQLException {
            var events = new JsonArray();
            result.add("events", events);
            if (metrics.isEmpty()) {
                result.addProperty("disabled", true);
                return;
            }
            long since = Math.max(from.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(), now - retentionDays * 86400000L);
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
