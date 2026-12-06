package io.github.lvlahti.playerstatus;

import java.time.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.Openable;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.*;
import io.papermc.paper.event.player.*;
import com.destroystokyo.paper.event.player.PlayerElytraBoostEvent;

final class AdvancedActivity implements Listener {
    private final PlayerStatus plugin;
    private final NamespacedKey arrowOwner, arrowHit, crystalAttacker;
    private final Map<UUID,Sample> samples=new HashMap<>();
    private record Interaction(Player player,int tick){}
    private final Map<Block,Interaction> explosiveClicks=new HashMap<>();
    private void rememberExplosionClick(Player p,Block block){
        int tick=Bukkit.getCurrentTick();
        if(explosiveClicks.size()>=4096)explosiveClicks.clear();
        explosiveClicks.put(block,new Interaction(p,tick));
        if(block.getBlockData() instanceof org.bukkit.block.data.type.Bed bed){
            BlockFace face=bed.getPart()==org.bukkit.block.data.type.Bed.Part.FOOT?bed.getFacing():bed.getFacing().getOppositeFace();
            explosiveClicks.put(block.getRelative(face),new Interaction(p,tick));
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void blockExplosion(BlockExplodeEvent e){
        Block b=e.getBlock();Material m=e.getExplodedBlockState().getType();
        if(m!=Material.RESPAWN_ANCHOR&&!m.name().endsWith("_BED"))return;
        Interaction i=explosiveClicks.remove(b);
        if(i==null||i.tick()!=Bukkit.getCurrentTick())return;
        Player p=i.player();
        plugin.record(p,m==Material.RESPAWN_ANCHOR?"anchorexplode":"bedexplode",b.getLocation(),"same_tick_interaction",null);
        if(plugin.eligible(p)){
            count(p,"explosiondamage",m.name(),e.blockList().size());
            plugin.auditOnly(p,"explosiondamage",b.getLocation(),"blocks="+e.blockList().size());
        }
    }
    private static final class Sample{
        String chunk="",biome="";LocalDate day;long last,flight;boolean gliding;int jump;
    }
    AdvancedActivity(PlayerStatus plugin){
        this.plugin=plugin;arrowOwner=new NamespacedKey(plugin,"tracked_arrow");
        arrowHit=new NamespacedKey(plugin,"tracked_arrow_hit");crystalAttacker=new NamespacedKey(plugin,"crystal_attacker");
    }
    private void count(Player p,String metric,String detail,long value){plugin.count(p,metric,detail,value);}
    private static Player source(Entity e){
        if(e instanceof Player p)return p;
        if(e instanceof Projectile q&&q.getShooter() instanceof Player p)return p;
        if(e instanceof TNTPrimed t&&t.getSource() instanceof Player p)return p;
        return null;
    }
    private static long milli(double n){return Math.max(0,Math.round(n*1000));}
    void start(Player p){
        Sample s=new Sample();s.last=System.nanoTime();s.gliding=p.isGliding();s.jump=p.getStatistic(Statistic.JUMP);samples.put(p.getUniqueId(),s);sample(p);
    }
    void sampleAll(){explosiveClicks.clear();plugin.getServer().getOnlinePlayers().forEach(this::sample);}
    private void sample(Player p){
        Sample s=samples.get(p.getUniqueId());if(s==null)return;
        long now=System.nanoTime(),elapsed=Math.max(0,(now-s.last)/1_000_000L);s.last=now;
        int jumps=p.getStatistic(Statistic.JUMP);long delta=Math.max(0L,(long)jumps-s.jump);s.jump=jumps;
        if(!plugin.eligible(p)){s.flight=0;s.gliding=false;return;}
        count(p,"jump",null,delta);
        Location l=p.getLocation();World w=p.getWorld();UUID id=p.getUniqueId();
        LocalDate day=LocalDate.now(ZoneOffset.UTC);
        String chunk=w.getUID()+":"+ (l.getBlockX()>>4)+":"+(l.getBlockZ()>>4);
        String biome=l.getBlock().getBiome().getKey().toString();
        if(!day.equals(s.day)||!chunk.equals(s.chunk)){plugin.unique(p,"chunkvisited",chunk);s.chunk=chunk;}
        if(!day.equals(s.day)||!biome.equals(s.biome)){plugin.unique(p,"biomediscovered",biome);s.biome=biome;}
        s.day=day;
        plugin.add(id,"maxheight",l.getBlockY());plugin.add(id,"minheight",l.getBlockY());
        Location spawn=w.getSpawnLocation();double dx=l.getX()-spawn.getX(),dz=l.getZ()-spawn.getZ();
        plugin.add(id,"maxdistance",Math.round(Math.hypot(dx,dz)));
        plugin.add(id,"survivalstreak",p.getStatistic(Statistic.TIME_SINCE_DEATH)*50L);
        if(p.isGliding()&&s.gliding){s.flight+=elapsed;plugin.add(id,"longestflight",s.flight);}
        else s.flight=0;
        s.gliding=p.isGliding();
    }
    @EventHandler(priority=EventPriority.MONITOR) public void join(PlayerJoinEvent e){start(e.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void quit(PlayerQuitEvent e){sample(e.getPlayer());samples.remove(e.getPlayer().getUniqueId());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void glide(EntityToggleGlideEvent e){
        if(e.getEntity() instanceof Player p){sample(p);Sample s=samples.get(p.getUniqueId());if(s!=null){s.gliding=e.isGliding();s.flight=0;}}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void bucket(PlayerBucketEmptyEvent e){
        String metric=e.getBucket()==Material.LAVA_BUCKET?"lavaplace":e.getBucket()==Material.WATER_BUCKET?"waterplace":null;
        if(metric!=null)plugin.record(e.getPlayer(),metric,e.getBlock().getLocation(),e.getBucket().name(),null);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void fill(PlayerBucketFillEvent e){
        plugin.record(e.getPlayer(),"bucketfill",e.getBlock().getLocation(),e.getItemStack()==null?"unknown":e.getItemStack().getType().name(),e.getItemStack()==null?"unknown":e.getItemStack().getType().name());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void entityPlace(EntityPlaceEvent e){
        if(e.getPlayer()!=null&&e.getEntity() instanceof EnderCrystal)plugin.record(e.getPlayer(),"crystalplace",e.getEntity().getLocation(),"placed",null);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void damage(EntityDamageEvent e){
        Player attacker=e instanceof EntityDamageByEntityEvent d?source(d.getDamager()):null;
        if(attacker!=null&&e.getEntity() instanceof EnderCrystal crystal)
            crystal.getPersistentDataContainer().set(crystalAttacker,PersistentDataType.STRING,attacker.getUniqueId().toString());
        if(e.getEntity() instanceof LivingEntity&&attacker!=null)count(attacker,"damagedealt",e.getEntityType().name(),milli(e.getFinalDamage()));
        if(e.getEntity() instanceof Player p){
            count(p,"damagetaken",e.getCause().name(),milli(e.getFinalDamage()));
            if(e.getCause()==EntityDamageEvent.DamageCause.DROWNING)count(p,"drowning",null,1);
            if(e.isApplicable(EntityDamageEvent.DamageModifier.BLOCKING)&&e.getDamage(EntityDamageEvent.DamageModifier.BLOCKING)<0)count(p,"shieldblock",null,1);
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void explode(EntityExplodeEvent e){
        Player p=source(e.getEntity());
        if(e.getEntity() instanceof EnderCrystal crystal){
            String id=crystal.getPersistentDataContainer().get(crystalAttacker,PersistentDataType.STRING);
            if(id!=null){try{p=plugin.getServer().getPlayer(UUID.fromString(id));}catch(IllegalArgumentException ignored){}}
            if(p!=null)plugin.record(p,"crystalexplode",e.getLocation(),"blocks="+e.blockList().size(),null);
        }
        if(p!=null&&plugin.eligible(p)){
            count(p,"explosiondamage",e.getEntityType().name(),e.blockList().size());
            // Audit entry counts explosions, while the metric counts destroyed blocks.
            plugin.auditOnly(p,"explosiondamage",e.getLocation(),"blocks="+e.blockList().size());
        }
    }
    @EventHandler(priority=EventPriority.MONITOR) public void death(EntityDeathEvent e){
        if(e instanceof PlayerDeathEvent d){
            var cause=d.getEntity().getLastDamageCause();
            count(d.getEntity(),"deathcause",cause==null?"unknown":cause.getCause().name(),1);
        }else{
            Player killer=e.getEntity().getKiller();if(killer==null)return;
            if(e.getEntity() instanceof Tameable t&&t.isTamed()&&t.getOwner()!=null&&!t.getOwner().getUniqueId().equals(killer.getUniqueId()))
                plugin.record(killer,"petkill",e.getEntity().getLocation(),e.getEntityType().name(),e.getEntityType().name());
            if(e.getEntity() instanceof EnderDragon||e.getEntity() instanceof Wither)count(killer,"bosskill",e.getEntityType().name(),1);
        }
    }
    // A cancelled event is not proof of a specific protection plugin; named accordingly in documentation.
    @EventHandler(priority=EventPriority.MONITOR) public void deniedBreak(BlockBreakEvent e){if(e.isCancelled())plugin.record(e.getPlayer(),"protectedattempt",e.getBlock().getLocation(),"cancelled_break", "break");}
    @EventHandler(priority=EventPriority.MONITOR) public void deniedPlace(BlockPlaceEvent e){if(e.isCancelled())plugin.record(e.getPlayer(),"protectedattempt",e.getBlock().getLocation(),"cancelled_place","place");}
    private static boolean container(InventoryType type){return type==InventoryType.CHEST||type==InventoryType.BARREL||type==InventoryType.SHULKER_BOX||type==InventoryType.ENDER_CHEST||type==InventoryType.HOPPER||type==InventoryType.DISPENSER||type==InventoryType.DROPPER;}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void open(InventoryOpenEvent e){
        if(!(e.getPlayer() instanceof Player p))return;
        String m=switch(e.getInventory().getType()){case CHEST->"chestopen";case SHULKER_BOX->"shulkeropen";case ENDER_CHEST->"enderchestopen";default->null;};
        if(m==null)return;Location l=e.getInventory().getLocation();if(l!=null)plugin.record(p,m,l,"opened",null);else count(p,m,null,1);
    }
    private static int amount(ItemStack i){return i==null||i.getType().isAir()?0:i.getAmount();}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void inventory(InventoryClickEvent e){
        if(!(e.getWhoClicked() instanceof Player p)||e.getClickedInventory()==null)return;
        Inventory top=e.getView().getTopInventory();
        if(e.getRawSlot()<0||e.getRawSlot()>=top.getSize())return;
        ItemStack current=e.getCurrentItem(),cursor=e.getCursor();int n=amount(current),c=amount(cursor);
        if(container(top.getType())){
            switch(e.getAction()){
                case PICKUP_ALL,PICKUP_SOME,PICKUP_HALF,PICKUP_ONE -> {
                    int take=switch(e.getAction()){case PICKUP_ONE->1;case PICKUP_HALF->(n+1)/2;case PICKUP_SOME->Math.min(n,Math.max(0,current==null?0:current.getMaxStackSize()-c));default->n;};
                    if(current!=null)count(p,"containerwithdraw",current.getType().name(),take);
                }
                case PLACE_ALL,PLACE_SOME,PLACE_ONE -> {
                    int put=e.getAction()==InventoryAction.PLACE_ONE?1:Math.min(c,Math.max(0,Math.min(top.getMaxStackSize(),cursor.getMaxStackSize())-n));
                    count(p,"containerdeposit",cursor.getType().name(),put);
                }
                case SWAP_WITH_CURSOR -> {if(current!=null)count(p,"containerwithdraw",current.getType().name(),n);if(cursor!=null)count(p,"containerdeposit",cursor.getType().name(),c);}
                default -> {} // complex transfers intentionally excluded instead of guessing
            }
        }
        if(e.getSlotType()!=InventoryType.SlotType.RESULT||n<=0||e.getAction()!=InventoryAction.PICKUP_ALL||c!=0)return;
        switch(top.getType()){
            case ANVIL -> {count(p,"anviluse",null,1);if(top instanceof AnvilInventory a && a.getItem(0)!=null && a.getItem(0).getItemMeta() instanceof org.bukkit.inventory.meta.Damageable old && current.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable fresh && fresh.getDamage()<old.getDamage())count(p,"itemrepair",current.getType().name(),1);}
            case GRINDSTONE -> count(p,"grindstoneuse",null,1);
            case SMITHING -> {if(current.getType().name().startsWith("NETHERITE_"))count(p,"smithing",current.getType().name(),n);}
            default -> {}
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void interact(PlayerInteractEvent e){
        if(e.getHand()!=EquipmentSlot.HAND||e.getAction()!=Action.RIGHT_CLICK_BLOCK||e.getClickedBlock()==null||e.useInteractedBlock()==Event.Result.DENY)return;
        Block b=e.getClickedBlock();Material m=b.getType();
        if(m.name().endsWith("_DOOR")&&b.getBlockData() instanceof Openable o&&!o.isOpen()&&m!=Material.IRON_DOOR)count(e.getPlayer(),"dooropen",m.name(),1);
        if(m==Material.LEVER)count(e.getPlayer(),"leveruse",null,1);
        if(m.name().endsWith("_BUTTON"))count(e.getPlayer(),"buttonpress",m.name(),1);
        if(m.name().endsWith("_BED"))count(e.getPlayer(),"beduse",m.name(),1);
        if(m==Material.RESPAWN_ANCHOR||m.name().endsWith("_BED"))rememberExplosionClick(e.getPlayer(),b);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void name(PlayerNameEntityEvent e){count(e.getPlayer(),"nametaguse",e.getEntity().getType().name(),1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void projectile(ProjectileLaunchEvent e){
        if(!(e.getEntity().getShooter() instanceof Player p))return;
        Projectile q=e.getEntity();
        if(q instanceof AbstractArrow && !(q instanceof Trident)&&plugin.eligible(p)){
            count(p,"arrowshot",q.getType().name(),1);q.getPersistentDataContainer().set(arrowOwner,PersistentDataType.STRING,p.getUniqueId().toString());
        }
        if(q instanceof Trident)count(p,"tridentthrow",null,1);
        if(q instanceof EnderPearl)count(p,"pearlthrow",null,1);
        if(q instanceof ThrownPotion)count(p,"potionuse","thrown",1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void hit(ProjectileHitEvent e){
        Projectile q=e.getEntity();if(!(e.getHitEntity() instanceof LivingEntity)||!(q.getShooter() instanceof Player p))return;
        var data=q.getPersistentDataContainer();
        if(!p.getUniqueId().toString().equals(data.get(arrowOwner,PersistentDataType.STRING))||data.has(arrowHit))return;
        data.set(arrowHit,PersistentDataType.BYTE,(byte)1);count(p,"arrowhit",e.getHitEntity().getType().name(),1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void shield(PlayerShieldDisableEvent e){Player p=source(e.getDamager());if(p!=null)count(p,"shieldbreak",null,1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void totem(EntityResurrectEvent e){if(e.getEntity() instanceof Player p&&e.getHand()!=null)count(p,"totemuse",null,1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void pickup(EntityPickupItemEvent e){
        if(e.getEntity() instanceof Player p){var i=e.getItem().getItemStack();count(p,"itempickup",i.getType().name(),i.getAmount()-e.getRemaining());}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void drop(PlayerDropItemEvent e){var i=e.getItemDrop().getItemStack();count(e.getPlayer(),"itemdrop",i.getType().name(),i.getAmount());}
    @EventHandler(priority=EventPriority.MONITOR) public void broken(PlayerItemBreakEvent e){count(e.getPlayer(),"itembreak",e.getBrokenItem().getType().name(),1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void mend(PlayerItemMendEvent e){if(e.getRepairAmount()>0)count(e.getPlayer(),"itemrepair",e.getItem().getType().name(),1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void enchant(EnchantItemEvent e){count(e.getEnchanter(),"enchant",e.getItem().getType().name(),1);}
    @EventHandler(priority=EventPriority.MONITOR) public void xp(PlayerExpChangeEvent e){int amount=e.getAmount();if(amount>0)count(e.getPlayer(),"xpgained",null,amount);else if(amount<0)count(e.getPlayer(),"xpspent",null,-(long)amount);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void consume(PlayerItemConsumeEvent e){
        Material m=e.getItem().getType();Player p=e.getPlayer();
        if(m.isEdible())count(p,"foodeaten",m.name(),1);
        if(m==Material.GOLDEN_APPLE||m==Material.ENCHANTED_GOLDEN_APPLE)count(p,"goldenapple",m.name(),1);
        if(m==Material.POTION)count(p,"potionuse","drink",1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void heal(EntityRegainHealthEvent e){if(e.getEntity() instanceof Player p)count(p,"healthregain",e.getRegainReason().name(),milli(e.getAmount()));}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void sleep(PlayerBedEnterEvent e){if(e.getBedEnterResult()==PlayerBedEnterEvent.BedEnterResult.OK)count(e.getPlayer(),"sleep",null,1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void poison(EntityPotionEffectEvent e){if(e.getEntity() instanceof Player p&&e.getNewEffect()!=null&&e.getOldEffect()==null&&e.getNewEffect().getType().equals(org.bukkit.potion.PotionEffectType.POISON))count(p,"poisoned",null,1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void fire(EntityCombustEvent e){if(e.getEntity() instanceof Player p&&p.getFireTicks()<=0)count(p,"caughtfire",null,1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e){
        count(e.getPlayer(),"teleport",e.getCause().name(),1);
        if(e.getCause()==PlayerTeleportEvent.TeleportCause.NETHER_PORTAL)count(e.getPlayer(),"netherportal",null,1);
        if(e.getCause()==PlayerTeleportEvent.TeleportCause.END_PORTAL)count(e.getPlayer(),"endportal",null,1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void firework(PlayerElytraBoostEvent e){count(e.getPlayer(),"fireworkuse","elytra",1);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void trade(PlayerTradeEvent e){
        Player p=e.getPlayer();var recipe=e.getTrade();count(p,"villagertrade",recipe.getResult().getType().name(),1);
        var ingredients=recipe.getIngredients();
        for(int i=0;i<ingredients.size();i++){
            ItemStack item=i==0?recipe.getAdjustedIngredient1():ingredients.get(i);
            if(item.getType()==Material.EMERALD)count(p,"emeraldspent",null,item.getAmount());
        }
        if(recipe.getResult().getType()==Material.EMERALD)count(p,"emeraldearned",null,recipe.getResult().getAmount());
    }
}
