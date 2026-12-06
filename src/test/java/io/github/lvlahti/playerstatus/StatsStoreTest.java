package io.github.lvlahti.playerstatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class StatsStoreTest {
    @TempDir Path dir;
    @Test void persistsAndAggregatesWithoutDoubleCounting() throws Exception {
        UUID id=UUID.randomUUID();Clock clock=Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"),ZoneOffset.UTC);
        LocalDate day=LocalDate.now(clock);Path file=dir.resolve("stats.db");
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            store.identify(id,"Alex");store.add(id,"kill",2);store.add(id,"kill",3);
            store.add(id,"killstreak",3);store.add(id,"killstreak",1);
            store.add(id,"mobkill:zombie",4);
            var s=store.query("alex",day,day).get(5,TimeUnit.SECONDS);
            assertEquals(5L,s.values().get("kill").longValue());assertEquals(3L,s.values().get("killstreak").longValue());
            store.add(id,"kill",1);
        }
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            var s=store.query(id.toString(),day,day).get(5,TimeUnit.SECONDS);
            assertEquals(6L,s.values().get("kill").longValue());
            assertEquals(4L,s.values().get("mobkill:zombie").longValue());
            assertTrue(store.query("Alex",day.minusDays(1),day.minusDays(1)).get().values().isEmpty());
            assertNull(store.query("missing",day,day).get());
        }
    }
    @Test void auditPersistsAndFiltersSeparatelyFromCounters() throws Exception {
        UUID id=UUID.randomUUID();Clock clock=Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"),ZoneOffset.UTC);
        Path file=dir.resolve("audit.db");
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            store.identify(id,"Alex");
            store.add(id,"tntplace",3);
            store.audit(new StatsStore.Audit(id,clock.millis()-1000,"tntplace","world-id","world",1,64,-2,"placed"));
            store.audit(new StatsStore.Audit(id,clock.millis()-31*86400000L,"tntplace","world-id","world",9,64,9,"old"));
            store.audit(new StatsStore.Audit(id,clock.millis()-500,"flintuse","world-id","world",2,65,3,"STONE"));
        }
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            var page=store.queryAudit("Alex","tntplace",20,Long.MAX_VALUE).get(5,TimeUnit.SECONDS);
            assertEquals(1,page.events().size());
            assertEquals(-2,page.events().getFirst().z());
            assertTrue(store.queryAudit("Alex","tntplace",20,clock.millis()-1000).get().events().isEmpty());
            assertEquals(1,store.queryAudit("Alex","flintuse",20,Long.MAX_VALUE).get().events().size());
            assertEquals(3L,store.query("Alex",LocalDate.now(clock),LocalDate.now(clock)).get().values().get("tntplace").longValue());
        }
    }
    @Test void distinctVisitsAndSignedExtremaSurviveFlushAndRestart() throws Exception {
        UUID id=UUID.randomUUID();Clock clock=Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"),ZoneOffset.UTC);
        Path file=dir.resolve("exploration.db");LocalDate day=LocalDate.now(clock);
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            store.identify(id,"Alex");
            store.add(id,"@chunkvisited:world:1:2",1);store.add(id,"@chunkvisited:world:1:2",1);
            store.add(id,"@chunkvisited:world:2:2",1);
            store.add(id,"maxheight",-15);store.add(id,"maxheight",-2);
            store.add(id,"minheight",-15);store.add(id,"minheight",-32);
            store.add(id,"maxbalance",300);store.add(id,"maxbalance",50);
        }
        try(var store=new StatsStore(file,60,Logger.getAnonymousLogger(),clock)){
            store.add(id,"@chunkvisited:world:1:2",1);store.add(id,"maxheight",10);store.add(id,"minheight",-1);
            var values=store.query("Alex",day,day).get(5,TimeUnit.SECONDS).values();
            assertEquals(2L,values.get("chunkvisited").longValue());
            assertEquals(10L,values.get("maxheight").longValue());assertEquals(-32L,values.get("minheight").longValue());
            assertEquals(300L,values.get("maxbalance").longValue());assertFalse(values.keySet().stream().anyMatch(k->k.startsWith("@")));
        }
    }
}
