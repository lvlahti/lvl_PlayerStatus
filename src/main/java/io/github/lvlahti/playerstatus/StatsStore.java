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
            s.execute("PRAGMA user_version=1");
        }
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        worker.scheduleWithFixedDelay(this::safeFlush, seconds, seconds, TimeUnit.SECONDS);
    }
    private static boolean maximum(String metric) { return metric.equals("killstreak") || metric.equals("longest_session_ms"); }
    private static long combine(Key k, long a, long b) { return maximum(k.metric()) ? Math.max(a,b) : a+b; }
    void identify(UUID id, String name) {
        synchronized(lock) { if (!closed) names.put(id,new Identity(id,name,clock.millis())); }
    }
    void add(UUID id, String metric, long amount) {
        if (amount <= 0) return;
        Key k = new Key(id, LocalDate.now(clock), metric);
        synchronized(lock) { if (!closed) pending.merge(k,amount,(a,b)->combine(k,a,b)); }
    }
    private void safeFlush() {
        try { flush(); } catch (SQLException e) { log.warning("Stats flush failed; retaining batch: "+e.getMessage()); }
    }
    private void flush() throws SQLException {
        Map<Key,Long> batch; Map<UUID,Identity> ids;
        synchronized(lock) { batch=pending; pending=new HashMap<>(); ids=names; names=new HashMap<>(); }
        if (batch.isEmpty() && ids.isEmpty()) return;
        try {
            db.setAutoCommit(false);
            try (PreparedStatement p=db.prepareStatement("INSERT INTO players VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,seen=excluded.seen WHERE excluded.seen>=players.seen");
                 PreparedStatement a=db.prepareStatement("INSERT INTO stats VALUES(?,?,?,?) ON CONFLICT(uuid,day,metric) DO UPDATE SET value=stats.value+excluded.value");
                 PreparedStatement m=db.prepareStatement("INSERT INTO stats VALUES(?,?,?,?) ON CONFLICT(uuid,day,metric) DO UPDATE SET value=MAX(stats.value,excluded.value)")) {
                for (Identity i:ids.values()) { p.setString(1,i.id().toString()); p.setString(2,i.name()); p.setLong(3,i.seen()); p.addBatch(); }
                p.executeBatch();
                for (var e:batch.entrySet()) {
                    Key k=e.getKey(); PreparedStatement q=maximum(k.metric())?m:a;
                    q.setString(1,k.player().toString()); q.setString(2,k.day().toString()); q.setString(3,k.metric()); q.setLong(4,e.getValue()); q.addBatch();
                }
                a.executeBatch(); m.executeBatch(); db.commit();
            }
        } catch(SQLException e) {
            try { db.rollback(); } catch(SQLException rollback) { e.addSuppressed(rollback); }
            synchronized(lock) {
                batch.forEach((k,v)->pending.merge(k,v,(a,b)->combine(k,a,b)));
                ids.forEach((k,v)->names.merge(k,v,(a,b)->a.seen()>=b.seen()?a:b));
            }
            throw e;
        } finally { db.setAutoCommit(true); }
    }
    CompletableFuture<Snapshot> query(String player, LocalDate from, LocalDate to) {
        if (!queries.tryAcquire()) return CompletableFuture.failedFuture(new IllegalStateException("Stats query queue full"));
        var future=new CompletableFuture<Snapshot>();
        try {
            synchronized(lock) {
                if(closed) throw new RejectedExecutionException("Closed");
                worker.execute(()->{
                    try { flush(); future.complete(read(player,from,to)); }
                    catch(Exception e) { future.completeExceptionally(e); }
                    finally { queries.release(); }
                });
            }
        } catch(RejectedExecutionException e) { queries.release(); future.completeExceptionally(e); }
        return future;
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
        try (PreparedStatement p=db.prepareStatement("SELECT metric,CASE WHEN metric IN ('killstreak','longest_session_ms') THEN MAX(value) ELSE SUM(value) END FROM stats WHERE uuid=? AND day BETWEEN ? AND ? GROUP BY metric")) {
            p.setString(1,id); p.setString(2,from.toString()); p.setString(3,to.toString());
            try(ResultSet r=p.executeQuery()) { while(r.next()) values.put(r.getString(1),r.getLong(2)); }
        }
        return new Snapshot(UUID.fromString(id),name,Collections.unmodifiableMap(values));
    }
    @Override public void close() {
        synchronized(lock) {
            if(closed) return; closed=true;
            worker.execute(()->{safeFlush(); synchronized(lock){if(!pending.isEmpty()||!names.isEmpty())log.severe("Unpersisted stats remain at shutdown");} try{db.close();}catch(SQLException e){log.warning(e.toString());}});
            worker.shutdown();
        }
        try { if(!worker.awaitTermination(15,TimeUnit.SECONDS)) log.severe("Stats writer still draining after shutdown timeout"); }
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
