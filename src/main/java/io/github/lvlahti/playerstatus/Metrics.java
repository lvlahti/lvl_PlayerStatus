package io.github.lvlahti.playerstatus;
import java.util.*;
final class Metrics {
    static final Set<String> KEYS=Collections.unmodifiableSet(new TreeSet<>(List.of(
        "bedexplode","anchorexplode","lavaplace","waterplace","bucketfill","explosiondamage","crystalplace","crystalexplode","petkill","protectedattempt","chestopen","shulkeropen","enderchestopen","containerwithdraw","containerdeposit","dooropen","leveruse","buttonpress","beduse","nametaguse","damagedealt","damagetaken","arrowshot","arrowhit","accuracy","shieldblock","shieldbreak","totemuse","deathcause","bosskill","potionuse","tridentthrow","itempickup","itemdrop","itembreak","itemrepair","enchant","anviluse","grindstoneuse","smithing","xpgained","xpspent","foodeaten","goldenapple","healthregain","sleep","survivalstreak","poisoned","caughtfire","drowning","jump","teleport","pearlthrow","fireworkuse","netherportal","endportal","chunkvisited","biomediscovered","maxheight","minheight","maxdistance","longestflight","villagertrade","emeraldspent","emeraldearned","brew","moneyearned","moneyspent","transactions","maxbalance",
        "kill","death","qualifiedkill","killstreak","mobkill","spawnermobkill","naturalmobkill",
        "mine","naturalore","diamonds","diamonddrops","blockbreak","blockplace",
        "saplingplant","treegrown","cropplant","cropharvest","cropdrops",
        "fishcatch","fishingloot","fishingtreasure","breed","tame","craft","smelt",
        "walk_cm","sprint_cm","crouch_cm","swim_cm","fly_cm","elytra_cm","boat_cm","ride_cm",
        "tntplace","tntprime","tntexplode","flintuse","fireignite","worldchange","dimensionchange","playtime_ms","active_ms","afk_ms","joins","worldentry","longest_session_ms","kd"
    )));
    static final Set<String> AUDIT=Set.of("kill","bedexplode","anchorexplode","lavaplace","waterplace","bucketfill","crystalplace","crystalexplode","explosiondamage","petkill","protectedattempt","chestopen","shulkeropen","enderchestopen","tntplace","tntprime","tntexplode","flintuse","fireignite","worldchange","dimensionchange");
    static String normalize(String s){return s.toLowerCase(Locale.ROOT);}
}
