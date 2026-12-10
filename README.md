# lvl_PlayerStatus

Initial development version for Paper/Purpur 26.3, Java 25. Maven target uses the same Paper API coordinate as Minecraft_server_finder's operator bridge.

## Build / install

Run `mvn clean verify` with JDK 25, or download the JAR from the successful GitHub Actions Build PlayerStatus artifact. Copy `target/lvl_PlayerStatus.jar` to plugins/ and restart. SQLite is bundled; no database server needed. Data lives in plugins/lvl_PlayerStatus/stats.db. Keep the WAL/SHM files with the database or use SQLite's online backup API; stop the server before copying the DB alone.

## Commands

```
/lvl_PlayerStatus help
/lvl_PlayerStatus all Alex
/lvl_PlayerStatus mobkill Alex
/lvl_PlayerStatus mobkill Alex zombie week
/lvl_PlayerStatus diamonds Alex
/lvl_PlayerStatus treegrown Alex today
/lvl_PlayerStatus cropharvest Alex wheat month
/lvl_PlayerStatus playtime_ms Alex
/lvl_PlayerStatus kd Alex
```

Metric and player lookup are case-insensitive; offline players who joined since installation are supported by UUID or last known name. Default period is lifetime since installation; today/week/month are UTC calendar day / trailing 7 / trailing 30 days. All metric keys are listed by help; each can be queried individually. `lvlplayerstatus.view` allows own stats; `lvlplayerstatus.others` defaults to OP. Console can query all.

## Metric definitions

- kill/death: raw PvP kills and deaths, killstreak: maximum consecutive credited kills, qualifiedkill: repeat-victim cooldown (in-memory, not cheat-proof), kd: kills divided by max(1,deaths).
- mobkill: all non-player living entities with a player killer; spawnermobkill: tagged spawner/trial-spawner mobs; naturalmobkill means not tagged by this plugin (includes breeding, eggs and pre-install mobs).
- mine: ore blocks broken; naturalore: ore blocks without known player placement; diamonds: unmarked diamond ore blocks broken; diamonddrops: actual diamond drops including Fortune and player-placed ore, excludes Silk Touch ore items.
- blockbreak/blockplace: player event counts, material breakdown.
- saplingplant: saplings placed; treegrown: structure growth credited to the stored planter, one tree per event, origin preferred for mixed-owner saplings. Natural growth works with offline planters.
- cropplant: player crop placement; cropharvest: mature ageable crop blocks, unmarked melons/pumpkins, manually broken column plants and right-click harvest events; cropdrops: item drops from these crop events, including seeds, not just edible yield.
- fishcatch: successful fishing item catches, fishingloot: non-fish catches, fishingtreasure: approximate vanilla treasure classification.
- breed/tame: credited to player breeder/owner; craft: item count via CRAFT_ITEM statistic event; smelt: items extracted manually from furnaces (not necessarily the person who started smelting).
- walk_cm/sprint_cm/crouch_cm/swim_cm/fly_cm/elytra_cm/boat_cm/ride_cm: deltas of native statistics; ride includes horse/pig/minecart.
- playtime_ms/active_ms/afk_ms: sampled wall-clock milliseconds (AFK estimated from sampled motion/rotation and interactions); joins/worldentry; longest_session_ms: max observed session duration.
- Metric breakdown is stored as metric:detail (e.g. mobkill:zombie). World entries use world UUID.

By default survival-only restricts activity counters, not connection time/world entries. disabled-metrics excludes both total and detail for a named metric. No historical import, GUI, rewards, leaderboards, MariaDB or automatic-farm ownership in this version.

## Performance / limitations

Listeners update in-memory daily aggregate counters; one worker performs transactional SQLite batch upserts with WAL. No SQL per block event, no continuous world scan, no per-tick movement listener. Movement sampled at configurable intervals. Queries flush pending batches then read on the same worker, with bounded outstanding queries; clean shutdown drains the worker. Hard crashes may lose recent unflushed counts; persistent disk failure retains batches in RAM. Date rollover during a sample can attribute seconds to the end day.

Provenance is stored in sparse chunk persistent data. This does not distinguish ore or fruit placed before installation, commands/WorldEdit, all indirect block changes, or plugin bypasses. Tree growth, piston/physics interactions, crafting variants and automatic farms need integration tests on the actual server. No guarantee against deliberate stat farming. Mixed-owner trees receive one credit by policy.

## Bridge contract (protocol 1)

The existing Minecraft_server_finder operator bridge uses optional plugin reflection (see TimeLimitAccess.java). This project exposes a read-only public Java method:

```java
CompletableFuture<String> finderPlayerStatus(String requestJson)
```

Request: {"player":"Alex","metric":"mobkill","detail":"zombie","period":"week"}

Response example: {"protocol":1,"serverId":"local","period":"week","from":"2026-11-30","to":"2026-12-06","found":true,"uuid":"00000000-0000-0000-0000-000000000001","name":"Alex","stats":{"mobkill:zombie":42}}

Omit detail to get total and breakdown, use metric all for every counter. Unknown player returns found=false; invalid requests and busy/database errors complete exceptionally. Do not block the Bukkit server thread awaiting this future. Future Bridge adapter should resolve plugin on server thread, call the method and await with timeout on an authenticated HTTP worker. Keep the existing SSH/loopback and authorization model. This version opens no network port and does not modify the Finder repository. No HTTP endpoint exists yet.

## Status

Initial implementation; CI compiles and runs the database persistence test. Live server compatibility, performance and event semantics require verification before production deployment.

## Finder panel API (protocol 2)

`finderPlayerStatusPanel(String)` is a Java API for the trusted server-side Finder Bridge. `capabilities` lists supported and disabled counters, supported audit event types and the server ID. `summary` accepts selected metric keys, `details` returns a page of one metric's searchable and sortable breakdown, and `series` returns bounded UTC day, week, or month buckets. Use the same player and period filters as protocol 1.

`audit` accepts a set of recorded event types, optional search text, and ascending or descending order. Continue using the response's pair of `before` and `beforeId` values so equal timestamps remain distinct. The trusted Bridge is responsible for authenticating operators and authorizing this call before requesting location history. The SQLite worker handles all panel queries and shares the existing bounded query queue.

## Activity audit (schema v2)

New lifetime/daily counters: tntplace, tntprime, tntexplode, flintuse, fireignite, worldchange, dimensionchange. TNT prime/explode are credited only when the server exposes an attributable player source; redstone/dispenser/unowned chain explosions are not assigned to a nearby player or guessed owner. Flintuse is a permitted right-click-on-block interaction, not proof of ignition; fireignite counts confirmed fire ignition by a player. Dimensionchange compares Bukkit world environments (NORMAL, NETHER, THE_END, CUSTOM), whereas worldchange counts actual cross-world moves, including same-environment worlds, not joins. Travel counters include all game modes; other new counters respect survival-only.

`/lvlps history Alex flintuse 20` shows recent UTC timestamp, world and XYZ. Other audit metrics work identically. Requires lvlplayerstatus.audit (OP default). Audit retention defaults to 30 days; counters persist independently. Audit rows are batched alongside counters and capped at 20,000 pending entries; overload may drop location records, not counters. Audit can be disabled independently. The trusted bridge may call `finderPlayerStatusAudit(String)` returning CompletableFuture<String>, with request {"player":"Alex","metric":"tntprime","limit":20,"before":1893456000000}; before is an exclusive Unix-ms cutoff, max 100 results (same-ms boundary may skip rows). Response contains found, uuid, name, serverId, protocol and events. Do not expose location history to ordinary users.

## Expanded statistics (experimental)

New advanced activity listener; commands use the same metric/player/detail/period grammar. Damage and healing counters store thousandths of health points; accuracy is percent of arrows launched that hit at least one living entity (cross-period or game-mode changes can affect ratio). Shield disabled, villager trade, and naming use Paper events. Exploration records sampled chunks and biomes as daily distinct keys, then queries count distinct keys across requested date range; sampled values can miss short visits or extrema. Distances are blocks; survivalstreak and longestflight are milliseconds. Travel sampling adds storage proportional to distinct visited chunks per day. Inventory transfer counts only simple cursor actions and excludes shift-click, hotbar, drag and bulk transfers. Anvil/grindstone/smithing count simple empty-cursor result pickups; mending counts repair events. Fireworkuse counts Elytra boosts only. Drowning counts damage events, not distinct episodes; xpspent counts negative XP change events only, not all enchant/anvil expenditure. Interaction counts may represent allowed attempts, not confirmed block state changes. Protectedattempt means cancelled block place/break, not proven protection-plugin denial. Crystal explosions use attributable player damage; indirect attribution is incomplete. Economy, bed/anchor explosion attribution and brewing attribution not implemented yet; no synthetic zero metrics for them. Live server validation required.

Bed and anchor explosions now have best-effort same-tick interaction correlation (exact block / bed halves); not guaranteed attribution and no proximity guesses. Brewing and economy keys are exposed for trusted external plugins through recordBrewing and recordEconomyTransaction; without a connected provider no events are recorded. Provider is responsible for exact ownership, deduplication and confirmed transactions. Currency amounts use integer minor units, one currency per server; do not combine currencies. API marks externalProviderMetrics; Finder should show not connected/unknown rather than treating zero as evidence of no activity. No economy provider or brewing attribution adapter is installed by this project yet.


### Finder comparison and cleanup

Bridge 1.12.0 sends one page of UUIDs to `compare` with the requested period and statistic keys. Named ore columns aggregate the corresponding Minecraft ore variants. Profiles without recorded data have no statistic values.

Automatic cleanup checks the stored interval in days, independent of the number of recent days to keep. New databases take defaults from `audit.cleanup-interval-days` (1) and `audit.retention-days` (30). Subsequent edits in Finder are saved in SQLite and take precedence over those defaults. The last automatic cleanup time persists across restarts. `audit-prune` applies a one-time age cutoff. `audit-delete` deletes history only for explicit UUIDs. Both operate only on audit events. SQLite reuses freed pages, so the file may retain its previous size. Bridge exposes the audit actions only when `player-status-audit` is enabled.

### Filtered history deletion

PlayerStatus records a Player Kill audit event going forward when audit logging and the kill metric are enabled. The event records the killer's UUID and the victim's name. Historical kill totals cannot recreate those events. Finder can delete one event type by selected UUIDs or globally, or all event types for selected UUIDs. The separate kill counters and K/D ratio are preserved.


### Operator Map events

Bridge 1.17.0 can request up to 240 audit entries for the current map rectangle and world over the last 24 hours, optionally filtered to a single audit metric. The audit permission also controls this view.
