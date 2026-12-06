package io.github.lvlahti.playerstatus;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.FurnaceExtractEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.persistence.*;

final class Activity implements Listener {
    private final PlayerStatus plugin;
    private final long afkMillis, repeatMillis;
    private final NamespacedKey spawner, streak;
    private final Map<UUID,Session> sessions=new HashMap<>();
    private final Map<Pair,Long> pvp=new HashMap<>();
    private long lastPrune;
    private record Pair(UUID killer,UUID victim){}
    private static final Map<Statistic,String> DISTANCES=Map.ofEntries(
        Map.entry(Statistic.WALK_ONE_CM,"walk_cm"),Map.entry(Statistic.SPRINT_ONE_CM,"sprint_cm"),
        Map.entry(Statistic.CROUCH_ONE_CM,"crouch_cm"),Map.entry(Statistic.SWIM_ONE_CM,"swim_cm"),
        Map.entry(Statistic.FLY_ONE_CM,"fly_cm"),Map.entry(Statistic.AVIATE_ONE_CM,"elytra_cm"),
        Map.entry(Statistic.BOAT_ONE_CM,"boat_cm"),Map.entry(Statistic.HORSE_ONE_CM,"ride_cm"),
        Map.entry(Statistic.MINECART_ONE_CM,"ride_cm"),Map.entry(Statistic.PIG_ONE_CM,"ride_cm"));
    private static final Set<Material> AGE_CROPS=EnumSet.of(Material.WHEAT,Material.CARROTS,Material.POTATOES,Material.BEETROOTS,Material.NETHER_WART,Material.COCOA);
    private static final Set<Material> FISH=EnumSet.of(Material.COD,Material.SALMON,Material.PUFFERFISH,Material.TROPICAL_FISH);
    private static final Set<Material> TREASURE=EnumSet.of(Material.ENCHANTED_BOOK,Material.NAME_TAG,Material.SADDLE,Material.NAUTILUS_SHELL);
    private static final class Session {
        long started,last,lastActive; Location location;
        final EnumMap<Statistic,Integer> distance=new EnumMap<>(Statistic.class);
    }
    Activity(PlayerStatus plugin){
        this.plugin=plugin;
        afkMillis=Math.max(1,plugin.getConfig().getInt("afk-seconds",120))*1000L;
        repeatMillis=Math.max(0,plugin.getConfig().getInt("pvp-repeat-seconds",300))*1000L;
        spawner=new NamespacedKey(plugin,"spawner");streak=new NamespacedKey(plugin,"kill_streak");
    }
    private static long now(){return System.nanoTime()/1_000_000L;}
    void start(Player p,boolean joined){
        plugin.identify(p);
        Session s=new Session();s.started=s.last=s.lastActive=now();s.location=p.getLocation();
        DISTANCES.keySet().forEach(k->s.distance.put(k,p.getStatistic(k)));
        sessions.put(p.getUniqueId(),s);
        if(joined){plugin.add(p.getUniqueId(),"joins",1);worldEntry(p);}
    }
    private void worldEntry(Player p){
        plugin.add(p.getUniqueId(),"worldentry",1);
        plugin.add(p.getUniqueId(),"worldentry:"+p.getWorld().getUID(),1);
    }
    private void touch(Player p){Session s=sessions.get(p.getUniqueId());if(s!=null)s.lastActive=now();}
    Boolean isAfk(UUID id) {
        var session = sessions.get(id);
        return session == null ? null : now() - session.lastActive >= afkMillis;
    }
    private void sample(Player p){
        Session s=sessions.get(p.getUniqueId());if(s==null)return;
        long t=now(), delta=Math.max(0,t-s.last);
        Location loc=p.getLocation();
        Location old=s.location;
        boolean moved=!Objects.equals(old.getWorld(),loc.getWorld())||old.getX()!=loc.getX()||old.getY()!=loc.getY()||old.getZ()!=loc.getZ()||old.getYaw()!=loc.getYaw()||old.getPitch()!=loc.getPitch();
        UUID id=p.getUniqueId();
        for(var e:DISTANCES.entrySet()){
            int value=p.getStatistic(e.getKey()), prior=s.distance.put(e.getKey(),value);
            long change=Math.max(0L,(long)value-prior);
            if(change>0){moved=true;if(plugin.eligible(p))plugin.add(id,e.getValue(),change);}
        }
        if(moved)s.lastActive=t;
        long active=Math.min(delta,Math.max(0L,s.lastActive+afkMillis-s.last));
        plugin.add(id,"playtime_ms",delta);plugin.add(id,"active_ms",active);plugin.add(id,"afk_ms",delta-active);
        plugin.add(id,"longest_session_ms",Math.max(0L,t-s.started));
        s.last=t;s.location=loc;
    }
    void sampleAll(){
        plugin.getServer().getOnlinePlayers().forEach(this::sample);
        long t=now();
        if(t-lastPrune>60_000L){pvp.entrySet().removeIf(e->t-e.getValue()>=repeatMillis);lastPrune=t;}
    }
    @EventHandler(priority=EventPriority.MONITOR) public void join(PlayerJoinEvent e){start(e.getPlayer(),true);}
    @EventHandler(priority=EventPriority.MONITOR) public void quit(PlayerQuitEvent e){sample(e.getPlayer());sessions.remove(e.getPlayer().getUniqueId());}
    @EventHandler(priority=EventPriority.MONITOR) public void world(PlayerChangedWorldEvent e){Player p=e.getPlayer();sample(p);worldEntry(p);
        String route=Metrics.normalize(e.getFrom().getEnvironment().name()+"_to_"+p.getWorld().getEnvironment().name());
        plugin.travel(p,"worldchange",p.getLocation(),e.getFrom().getName()+" -> "+p.getWorld().getName(),route);
        if(e.getFrom().getEnvironment()!=p.getWorld().getEnvironment())
            plugin.travel(p,"dimensionchange",p.getLocation(),e.getFrom().getName()+" -> "+p.getWorld().getName(),route);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void mode(PlayerGameModeChangeEvent e){sample(e.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void interact(PlayerInteractEvent e){
        touch(e.getPlayer());
        if(e.getAction()!=Action.RIGHT_CLICK_BLOCK||e.getMaterial()!=Material.FLINT_AND_STEEL||e.getClickedBlock()==null||e.useItemInHand()==Event.Result.DENY)return;
        Block b=e.getClickedBlock();
        plugin.record(e.getPlayer(),"flintuse",b.getLocation(),b.getType().name(),b.getType().name());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void entityInteract(PlayerInteractEntityEvent e){touch(e.getPlayer());}

    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void spawn(CreatureSpawnEvent e){
        if(e.getSpawnReason()==CreatureSpawnEvent.SpawnReason.SPAWNER||e.getSpawnReason().name().equals("TRIAL_SPAWNER"))
            e.getEntity().getPersistentDataContainer().set(spawner,PersistentDataType.BYTE,(byte)1);
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void death(EntityDeathEvent e){
        LivingEntity entity=e.getEntity();Player killer=entity.getKiller();
        if(entity instanceof Player victim){
            plugin.count(victim,"death",null,1);victim.getPersistentDataContainer().remove(streak);
            if(killer==null||killer.getUniqueId().equals(victim.getUniqueId())||!plugin.eligible(killer))return;
            touch(killer);plugin.record(killer,"kill",victim.getLocation(),victim.getName(),null);
            var data=killer.getPersistentDataContainer();
            int n=data.getOrDefault(streak,PersistentDataType.INTEGER,0)+1;
            data.set(streak,PersistentDataType.INTEGER,n);plugin.count(killer,"killstreak",null,n);
            long t=now();Pair pair=new Pair(killer.getUniqueId(),victim.getUniqueId());
            Long prior=pvp.get(pair);
            if(prior==null||t-prior>=repeatMillis){plugin.count(killer,"qualifiedkill",null,1);if(repeatMillis>0&&pvp.size()<100_000)pvp.put(pair,t);}
            return;
        }
        if(killer==null)return;
        touch(killer);
        String type=entity.getType().name();
        plugin.count(killer,"mobkill",type,1);
        boolean fromSpawner=entity.getPersistentDataContainer().has(spawner,PersistentDataType.BYTE);
        plugin.count(killer,fromSpawner?"spawnermobkill":"naturalmobkill",type,1);
    }

    // Sparse provenance stored with chunks: no global world scan or coordinate database lookup.
    private NamespacedKey key(Block b){return new NamespacedKey(plugin,"p_"+(b.getX()&15)+"_"+b.getY()+"_"+(b.getZ()&15));}
    private String mark(Block b){return b.getChunk().getPersistentDataContainer().get(key(b),PersistentDataType.STRING);}
    private void mark(Block b,String value){
        var data=b.getChunk().getPersistentDataContainer();
        if(value==null){if(data.has(key(b)))data.remove(key(b));}else data.set(key(b),PersistentDataType.STRING,value);
    }
    private static boolean sapling(Material m){return Tag.SAPLINGS.isTagged(m)||m==Material.MANGROVE_PROPAGULE;}
    private static boolean ore(Material m){return m.name().endsWith("_ORE")||m==Material.ANCIENT_DEBRIS;}
    private static boolean diamond(Material m){return m==Material.DIAMOND_ORE||m==Material.DEEPSLATE_DIAMOND_ORE;}
    private static boolean fruit(Material m){return m==Material.PUMPKIN||m==Material.MELON;}
    private static boolean column(Material m){return m==Material.SUGAR_CANE||m==Material.CACTUS||m==Material.BAMBOO||m==Material.KELP||m==Material.KELP_PLANT;}
    private static boolean crop(Material m){return AGE_CROPS.contains(m)||column(m)||m==Material.PUMPKIN_STEM||m==Material.MELON_STEM||m==Material.SWEET_BERRY_BUSH||m==Material.CAVE_VINES||m==Material.CAVE_VINES_PLANT;}
    private static boolean mature(Block b){return AGE_CROPS.contains(b.getType())&&b.getBlockData() instanceof Ageable a&&a.getAge()==a.getMaximumAge();}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void place(BlockPlaceEvent e){
        Player p=e.getPlayer();touch(p);
        if(e instanceof BlockMultiPlaceEvent multi){
            for(BlockState s:multi.getReplacedBlockStates())placed(p,s.getBlock());
        }else placed(p,e.getBlockPlaced());
    }
    private void placed(Player p,Block b){
        Material m=b.getType();plugin.count(p,"blockplace",m.name(),1);
        if(m==Material.TNT)plugin.record(p,"tntplace",b.getLocation(),"placed",null);
        if(sapling(m)){
            mark(b,plugin.eligible(p)?"s:"+p.getUniqueId():"x");
            plugin.count(p,"saplingplant",m.name(),1);
        }else if(ore(m)||fruit(m)){mark(b,"x");}
        else if(crop(m)){plugin.count(p,"cropplant",m.name(),1);}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void broken(BlockBreakEvent e){
        Block b=e.getBlock();Player p=e.getPlayer();Material m=b.getType();touch(p);
        plugin.count(p,"blockbreak",m.name(),1);
        if(ore(m)){
            plugin.count(p,"mine",m.name(),1);
            if(mark(b)==null){plugin.count(p,"naturalore",m.name(),1);if(diamond(m))plugin.count(p,"diamonds",null,1);}
            mark(b,null);
        }else if(fruit(m)){
            if(mark(b)==null)plugin.count(p,"cropharvest",m.name(),1);
            mark(b,null);
        }else if(sapling(m)){mark(b,null);}
        else if(mature(b)||column(m)){plugin.count(p,"cropharvest",m.name(),1);}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void drops(BlockDropItemEvent e){
        var state=e.getBlockState();Material m=state.getType();Player p=e.getPlayer();
        if(diamond(m)){
            long n=e.getItems().stream().map(Item::getItemStack).filter(i->i.getType()==Material.DIAMOND).mapToLong(i->i.getAmount()).sum();
            plugin.count(p,"diamonddrops",null,n);
        }
        boolean ripe=AGE_CROPS.contains(m)&&state.getBlockData() instanceof Ageable a&&a.getAge()==a.getMaximumAge();
        if(ripe||fruit(m)||column(m))for(Item item:e.getItems()){
            var stack=item.getItemStack();plugin.count(p,"cropdrops",stack.getType().name(),stack.getAmount());
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void harvest(PlayerHarvestBlockEvent e){
        touch(e.getPlayer());plugin.count(e.getPlayer(),"cropharvest",e.getHarvestedBlock().getType().name(),1);
        for(var i:e.getItemsHarvested())plugin.count(e.getPlayer(),"cropdrops",i.getType().name(),i.getAmount());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void grow(StructureGrowEvent e){
        // All consumed saplings in the generated structure, origin preferred; one tree = one credit.
        Block origin=e.getLocation().getBlock();
        List<Block> consumed=new ArrayList<>();
        if(sapling(origin.getType()))consumed.add(origin);
        for(BlockState state:e.getBlocks()){
            Block b=state.getBlock();
            if(sapling(b.getType())&&!sapling(state.getType())&&!b.equals(origin))consumed.add(b);
        }
        UUID owner=null;
        for(Block b:consumed){
            String tag=mark(b);
            if(owner==null&&tag!=null&&tag.startsWith("s:")){
                try{owner=UUID.fromString(tag.substring(2));}catch(IllegalArgumentException ignored){}
            }
            mark(b,null);
        }
        if(owner!=null){plugin.add(owner,"treegrown",1);plugin.add(owner,"treegrown:"+Metrics.normalize(e.getSpecies().name()),1);}
    }
    private void clearDestroyed(List<Block> blocks){for(Block b:blocks)if(ore(b.getType())||sapling(b.getType())||fruit(b.getType()))mark(b,null);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void explode(EntityExplodeEvent e){
        clearDestroyed(e.blockList());
        if(e.getEntity() instanceof TNTPrimed t && t.getSource() instanceof Player p)
            plugin.record(p,"tntexplode",e.getLocation(),"blocks="+e.blockList().size(),null);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void prime(TNTPrimeEvent e){
        Entity source=e.getPrimingEntity();Player player=null;
        if(source instanceof Player p)player=p;
        else if(source instanceof Projectile arrow && arrow.getShooter() instanceof Player p)player=p;
        else if(source instanceof TNTPrimed t && t.getSource() instanceof Player p)player=p;
        if(player!=null)plugin.record(player,"tntprime",e.getBlock().getLocation(),e.getCause().name(),e.getCause().name());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void ignite(BlockIgniteEvent e){
        if(e.getCause()==BlockIgniteEvent.IgniteCause.FLINT_AND_STEEL && e.getIgnitingEntity() instanceof Player p)
            plugin.record(p,"fireignite",e.getBlock().getLocation(),"flint_and_steel",null);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void explode(BlockExplodeEvent e){clearDestroyed(e.blockList());}
    private void move(List<Block> blocks,BlockFace direction){
        Map<Block,String> destinations=new HashMap<>();
        for(Block b:blocks)if(ore(b.getType())||sapling(b.getType())||fruit(b.getType())){
            destinations.put(b.getRelative(direction),mark(b));mark(b,null);
        }
        destinations.forEach(this::mark);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){move(e.getBlocks(),e.getDirection());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void piston(BlockPistonRetractEvent e){move(e.getBlocks(),e.getDirection().getOppositeFace());}

    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void fish(PlayerFishEvent e){
        if(e.getState()!=PlayerFishEvent.State.CAUGHT_FISH||!(e.getCaught() instanceof Item item))return;
        Player p=e.getPlayer();touch(p);var stack=item.getItemStack();Material m=stack.getType();
        plugin.count(p,"fishcatch",m.name(),1);
        if(!FISH.contains(m))plugin.count(p,"fishingloot",m.name(),1);
        if(TREASURE.contains(m)||((m==Material.BOW||m==Material.FISHING_ROD)&&!stack.getEnchantments().isEmpty()))
            plugin.count(p,"fishingtreasure",m.name(),1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void breed(EntityBreedEvent e){if(e.getBreeder() instanceof Player p){touch(p);plugin.count(p,"breed",e.getEntityType().name(),1);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void tame(EntityTameEvent e){if(e.getOwner() instanceof Player p){touch(p);plugin.count(p,"tame",e.getEntityType().name(),1);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void craft(PlayerStatisticIncrementEvent e){
        if(e.getStatistic()!=Statistic.CRAFT_ITEM||e.getMaterial()==null)return;
        touch(e.getPlayer());plugin.count(e.getPlayer(),"craft",e.getMaterial().name(),(long)e.getNewValue()-e.getPreviousValue());
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void smelt(FurnaceExtractEvent e){touch(e.getPlayer());plugin.count(e.getPlayer(),"smelt",e.getItemType().name(),e.getItemAmount());}
}
