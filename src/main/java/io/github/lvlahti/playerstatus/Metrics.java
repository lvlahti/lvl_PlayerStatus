package io.github.lvlahti.playerstatus;
import java.util.*;
final class Metrics {
    static final Set<String> KEYS=Collections.unmodifiableSet(new TreeSet<>(List.of(
        "kill","death","qualifiedkill","killstreak","mobkill","spawnermobkill","naturalmobkill",
        "mine","naturalore","diamonds","diamonddrops","blockbreak","blockplace",
        "saplingplant","treegrown","cropplant","cropharvest","cropdrops",
        "fishcatch","fishingloot","fishingtreasure","breed","tame","craft","smelt",
        "walk_cm","sprint_cm","crouch_cm","swim_cm","fly_cm","elytra_cm","boat_cm","ride_cm",
        "playtime_ms","active_ms","afk_ms","joins","worldentry","longest_session_ms","kd"
    )));
    static String normalize(String s){return s.toLowerCase(Locale.ROOT);}
}
