package io.github.lvlahti.playerstatus;

import java.nio.file.Path;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;

/** One writer; no disk access in listeners. Daily buckets retain history. */
final class StatsStore implements AutoCloseable {
    record Key(UUID player, LocalDate day, String metric) {}
    record Identity(UUID id, String name, long seen) {}
    record Snapshot(UUID uuid, String name, Map<String, Long> values) {}
    record Audit(UUID player,long time,String metric,String world,String worldName,int x,int y,int z,String detail) {}
    private List<Audit> audit = new ArrayList<>();
    private long droppedAudit;
    private static final long DAY_MS = 86_400_000L;
    private long lastCleanup;
    private int retentionDays;
    private int cleanupIntervalDays;
    void audit(Audit entry){ synchronized(lock){if(closed)return;if(audit.size()>=20000){droppedAudit++;return;}audit.add(entry);} }
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final Semaphore queries = new Semaphore(32);
    private final Object lock = new Object();
    private Map<Key, Long> pending = new HashMap<>();
    private Map<UUID, Identity> names = new HashMap<>();
    private final Logger log;
    private final Clock clock;
    private final Connection db;
    private boolean closed;

    StatsStore(Path path, int seconds, Logger log, Clock clock) throws Exception {
        this(path, seconds, log, clock, 1, 30);
    }

    StatsStore(Path path, int seconds, Logger log, Clock clock, int interval, int retention) throws Exception {
        this.log = log; this.clock = clock;
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("CREATE TABLE IF NOT EXISTS players(uuid TEXT PRIMARY KEY,name TEXT NOT NULL,seen INTEGER NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS player_names ON players(name COLLATE NOCASE,seen)");
            s.execute("CREATE TABLE IF NOT EXISTS stats(uuid TEXT NOT NULL,day TEXT NOT NULL,metric TEXT NOT NULL,value INTEGER NOT NULL,PRIMARY KEY(uuid,day,metric)) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS audit(id INTEGER PRIMARY KEY,uuid TEXT NOT NULL,time INTEGER NOT NULL,metric TEXT NOT NULL,world TEXT NOT NULL,world_name TEXT NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,detail TEXT NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS audit_player_metric ON audit(uuid,metric,time DESC,id DESC)");
            s.execute("CREATE INDEX IF NOT EXISTS audit_player_time ON audit(uuid,time DESC,id DESC)");
            s.execute("CREATE INDEX IF NOT EXISTS audit_time ON audit(time)");
            s.execute("CREATE INDEX IF NOT EXISTS audit_world_time ON audit(world,time DESC,id DESC)");
            s.execute("CREATE TABLE IF NOT EXISTS audit_policy(id INTEGER PRIMARY KEY CHECK(id=1),interval_days INTEGER NOT NULL,retention_days INTEGER NOT NULL,last_cleanup INTEGER NOT NULL)");
            s.execute("PRAGMA user_version=3");
        }
        try (var insert = db.prepareStatement("INSERT OR IGNORE INTO audit_policy VALUES(1,?,?,0)")) {
            insert.setInt(1, Math.clamp(interval, 1, 36500));
            insert.setInt(2, Math.clamp(retention, 1, 36500));
            insert.executeUpdate();
        }
        try (var query = db.createStatement(); var row = query.executeQuery("SELECT interval_days,retention_days,last_cleanup FROM audit_policy WHERE id=1")) {
            if (!row.next()) throw new SQLException("Missing audit policy");
            cleanupIntervalDays = row.getInt(1);
            retentionDays = row.getInt(2);
            lastCleanup = row.getLong(3);
        }
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        worker.scheduleWithFixedDelay(this::safeFlush, seconds, seconds, TimeUnit.SECONDS);
    }
    private static final Set<String> MAX_METRICS=Set.of("killstreak","longest_session_ms","survivalstreak","maxheight","maxdistance","longestflight","maxbalance");
    private static boolean maximum(String metric) { return metric.startsWith("@") || MAX_METRICS.contains(metric); }
    private static long combine(Key k, long a, long b) { return k.metric().equals("minheight")?Math.min(a,b):maximum(k.metric()) ? Math.max(a,b) : a+b; }
    void identify(UUID id, String name) {
        synchronized(lock) { if (!closed) names.put(id,new Identity(id,name,clock.millis())); }
    }
    void add(UUID id, String metric, long amount) {
        if (amount <= 0 && !metric.equals("minheight") && !metric.equals("maxheight")) return;
        Key k = new Key(id, LocalDate.now(clock), metric);
        synchronized(lock) { if (!closed) pending.merge(k,amount,(a,b)->combine(k,a,b)); }
    }
    private void safeFlush() {
        try { flush(); } catch (SQLException e) { log.warning("Stats flush failed; retaining batch: "+e.getMessage()); }
    }
    private void flush() throws SQLException {
        Map<Key,Long> batch; Map<UUID,Identity> ids; List<Audit> events; long lost;
        synchronized(lock) { batch=pending; pending=new HashMap<>(); ids=names; names=new HashMap<>(); events=audit; audit=new ArrayList<>(); lost=droppedAudit; droppedAudit=0; }
        if(lost>0)log.warning("Audit buffer full; dropped "+lost+" location records (counters retained)");
        long now = clock.millis();
        boolean prune = lastCleanup == 0 || now - lastCleanup >= cleanupIntervalDays * DAY_MS;
        if (batch.isEmpty() && ids.isEmpty() && events.isEmpty() && !prune) return;
        try {
            db.setAutoCommit(false);
            try (PreparedStatement p=db.prepareStatement("INSERT INTO players VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,seen=excluded.seen WHERE excluded.seen>=players.seen");
                 PreparedStatement a=db.prepareStatement("INSERT INTO stats VALUES(?,?,?,?) ON CONFLICT(uuid,day,metric) DO UPDATE SET value=stats.value+excluded.value");
                 PreparedStatement m=db.prepareStatement("INSERT INTO stats VALUES(?,?,?,?) ON CONFLICT(uuid,day,metric) DO UPDATE SET value=MAX(stats.value,excluded.value)");
                 PreparedStatement low=db.prepareStatement("INSERT INTO stats VALUES(?,?,?,?) ON CONFLICT(uuid,day,metric) DO UPDATE SET value=MIN(stats.value,excluded.value)")) {
                for (Identity i:ids.values()) { p.setString(1,i.id().toString()); p.setString(2,i.name()); p.setLong(3,i.seen()); p.addBatch(); }
                p.executeBatch();
                for (var e:batch.entrySet()) {
                    Key k=e.getKey(); PreparedStatement q=k.metric().equals("minheight")?low:maximum(k.metric())?m:a;
                    q.setString(1,k.player().toString()); q.setString(2,k.day().toString()); q.setString(3,k.metric()); q.setLong(4,e.getValue()); q.addBatch();
                }
                a.executeBatch(); m.executeBatch(); low.executeBatch();
                try(PreparedStatement q=db.prepareStatement("INSERT INTO audit(uuid,time,metric,world,world_name,x,y,z,detail) VALUES(?,?,?,?,?,?,?,?,?)")){
                    for(Audit event:events){
                        q.setString(1,event.player().toString());q.setLong(2,event.time());q.setString(3,event.metric());
                        q.setString(4,event.world());q.setString(5,event.worldName());q.setInt(6,event.x());q.setInt(7,event.y());q.setInt(8,event.z());q.setString(9,event.detail());q.addBatch();
                    }
                    q.executeBatch();
                }
                if (prune) {
                    pruneAudit(now, retentionDays);
                    try (var update = db.prepareStatement("UPDATE audit_policy SET last_cleanup=? WHERE id=1")) {
                        update.setLong(1, now);
                        update.executeUpdate();
                    }
                }
                db.commit();
                if (prune) lastCleanup = now;
            }
        } catch(SQLException e) {
            try { db.rollback(); } catch(SQLException rollback) { e.addSuppressed(rollback); }
            synchronized(lock) {
                int room=Math.max(0,20000-audit.size());int keep=Math.min(room,events.size());
                audit.addAll(0,events.subList(0,keep));droppedAudit+=events.size()-keep;
                batch.forEach((k,v)->pending.merge(k,v,(a,b)->combine(k,a,b)));
                ids.forEach((k,v)->names.merge(k,v,(a,b)->a.seen()>=b.seen()?a:b));
            }
            throw e;
        } finally { db.setAutoCommit(true); }
    }
    CompletableFuture<Snapshot> query(String player, LocalDate from, LocalDate to) {
        return readOnWorker(() -> read(player, from, to));
    }

    CompletableFuture<com.google.gson.JsonObject> panelQuery(PanelQueries.Request request) {
        return readOnWorker(() -> request.read(db, clock.millis()));
    }

    CompletableFuture<com.google.gson.JsonObject> mapAudit(PanelQueries.MapAudit request) {
        return readOnWorker(() -> request.read(db, clock.millis()));
    }

    CompletableFuture<com.google.gson.JsonObject> compare(PanelQueries.Comparison request) {
        return readOnWorker(() -> request.read(db));
    }

    CompletableFuture<com.google.gson.JsonObject> auditPolicy(Integer interval, Integer retention) {
        return readOnWorker(() -> {
            if (interval != null && retention != null) {
                try (var update = db.prepareStatement("UPDATE audit_policy SET interval_days=?,retention_days=? WHERE id=1")) {
                    update.setInt(1, interval);
                    update.setInt(2, retention);
                    update.executeUpdate();
                }
                cleanupIntervalDays = interval;
                retentionDays = retention;
            }
            var result = new com.google.gson.JsonObject();
            result.addProperty("intervalDays", cleanupIntervalDays);
            result.addProperty("retentionDays", retentionDays);
            if (lastCleanup != 0) result.addProperty("lastCleanup", lastCleanup);
            return result;
        });
    }

    CompletableFuture<com.google.gson.JsonObject> cleanupAudit(Integer keepDays, Set<String> players) {
        if (keepDays == null) return deleteAudit(players, false, "");
        return readOnWorker(() -> {
            var result = new com.google.gson.JsonObject();
            result.addProperty("deleted", pruneAudit(clock.millis(), keepDays));
            return result;
        });
    }

    CompletableFuture<com.google.gson.JsonObject> deleteAudit(Set<String> players, boolean all, String metric) {
        if (all ? !players.isEmpty() || metric.isEmpty() : players.isEmpty()) {
            throw new IllegalArgumentException("Select players or one audit type for all players");
        }
        return readOnWorker(() -> {
            String playerFilter = all ? "1=1" : "uuid IN (" + PanelQueries.placeholders(players) + ")";
            String metricFilter = metric.isEmpty() ? "" : " AND metric=?";
            try (var query = db.prepareStatement("DELETE FROM audit WHERE " + playerFilter + metricFilter)) {
                if (!all) PanelQueries.bind(query, 1, players);
                if (!metric.isEmpty()) query.setString(players.size() + 1, metric);
                var result = new com.google.gson.JsonObject();
                result.addProperty("deleted", query.executeUpdate());
                return result;
            }
        });
    }

    private int pruneAudit(long now, int keepDays) throws SQLException {
        try (var query = db.prepareStatement("DELETE FROM audit WHERE time<?")) {
            query.setLong(1, now - keepDays * DAY_MS);
            return query.executeUpdate();
        }
    }

    private <T> CompletableFuture<T> readOnWorker(Callable<T> read) {
        if (!queries.tryAcquire()) return CompletableFuture.failedFuture(new IllegalStateException("Stats query queue full"));
        var future=new CompletableFuture<T>();
        try {
            synchronized(lock) {
                if(closed) throw new RejectedExecutionException("Closed");
                worker.execute(()->{
                    try { flush(); future.complete(read.call()); }
                    catch(Exception e) { future.completeExceptionally(e); }
                    finally { queries.release(); }
                });
            }
        } catch(RejectedExecutionException e) { queries.release(); future.completeExceptionally(e); }
        return future;
    }
    record AuditPage(UUID uuid,String name,List<Audit> events){}
    CompletableFuture<AuditPage> queryAudit(String player,String metric,int limit,long before){
        if(!queries.tryAcquire())return CompletableFuture.failedFuture(new IllegalStateException("Stats query queue full"));
        var result=new CompletableFuture<AuditPage>();
        try{
            synchronized(lock){
                if(closed)throw new RejectedExecutionException("Closed");
                worker.execute(()->{
                    try{
                        flush();
                        var identity=read(player,LocalDate.of(1970,1,1),LocalDate.of(1970,1,1));
                        if(identity==null){result.complete(null);return;}
                        List<Audit> rows=new ArrayList<>();
                        try(var q=db.prepareStatement("SELECT time,metric,world,world_name,x,y,z,detail FROM audit WHERE uuid=? AND metric=? AND time<? ORDER BY time DESC,id DESC LIMIT ?")){
                            q.setString(1,identity.uuid().toString());q.setString(2,metric);q.setLong(3,before);q.setInt(4,limit);
                            try(var rs=q.executeQuery()){while(rs.next())rows.add(new Audit(identity.uuid(),rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5),rs.getInt(6),rs.getInt(7),rs.getString(8)));}
                        }
                        result.complete(new AuditPage(identity.uuid(),identity.name(),List.copyOf(rows)));
                    }catch(Exception e){result.completeExceptionally(e);}finally{queries.release();}
                });
            }
        }catch(RejectedExecutionException e){queries.release();result.completeExceptionally(e);}
        return result;
    }
    private Snapshot read(String player, LocalDate from, LocalDate to) throws SQLException {
        boolean uuid;
        try { UUID.fromString(player); uuid=true; } catch(IllegalArgumentException e) { uuid=false; }
        String id,name;
        try (PreparedStatement p=db.prepareStatement(uuid?"SELECT uuid,name FROM players WHERE uuid=?":"SELECT uuid,name FROM players WHERE name=? COLLATE NOCASE ORDER BY seen DESC LIMIT 1")) {
            p.setString(1,uuid?UUID.fromString(player).toString():player);
            try(ResultSet r=p.executeQuery()) { if(!r.next()) return null; id=r.getString(1); name=r.getString(2); }
        }
        Map<String,Long> values=new TreeMap<>();
        try (PreparedStatement p=db.prepareStatement("SELECT metric,CASE WHEN metric='minheight' THEN MIN(value) WHEN metric IN ('killstreak','longest_session_ms','survivalstreak','maxheight','maxdistance','longestflight','maxbalance') THEN MAX(value) ELSE SUM(value) END FROM stats WHERE uuid=? AND day BETWEEN ? AND ? AND metric NOT LIKE '@%' GROUP BY metric")) {
            p.setString(1,id); p.setString(2,from.toString()); p.setString(3,to.toString());
            try(ResultSet r=p.executeQuery()) { while(r.next()) values.put(r.getString(1),r.getLong(2)); }
        }
        try(PreparedStatement p=db.prepareStatement("SELECT substr(metric,2,instr(metric,':')-2),COUNT(DISTINCT metric) FROM stats WHERE uuid=? AND day BETWEEN ? AND ? AND metric LIKE '@%' GROUP BY 1")){
            p.setString(1,id);p.setString(2,from.toString());p.setString(3,to.toString());
            try(ResultSet r=p.executeQuery()){while(r.next())values.put(r.getString(1),r.getLong(2));}
        }
        return new Snapshot(UUID.fromString(id),name,Collections.unmodifiableMap(values));
    }
    @Override public void close() {
        synchronized(lock) {
            if(closed) return; closed=true;
            worker.execute(()->{safeFlush(); synchronized(lock){if(!pending.isEmpty()||!names.isEmpty()||!audit.isEmpty())log.severe("Unpersisted stats remain at shutdown");} try{db.close();}catch(SQLException e){log.warning(e.toString());}});
            worker.shutdown();
        }
        try { if(!worker.awaitTermination(15,TimeUnit.SECONDS)) log.severe("Stats writer still draining after shutdown timeout"); }
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
