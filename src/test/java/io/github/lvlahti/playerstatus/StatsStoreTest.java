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
}
