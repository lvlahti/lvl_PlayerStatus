package io.github.lvlahti.playerstatus;

import com.google.gson.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class PlayerStatus extends JavaPlugin implements TabExecutor {
    private StatsStore store;
    private Activity activity;
    private AdvancedActivity advanced;
    private String serverId;
    private Set<String> disabled;
    private boolean survivalOnly;
    private Set<String> auditMetrics;
    private final Gson gson=new Gson();
    @Override public void onEnable(){
        saveDefaultConfig();
        serverId=getConfig().getString("server-id","local");
        disabled=Set.copyOf(getConfig().getStringList("disabled-metrics").stream().map(Metrics::normalize).toList());
        survivalOnly=getConfig().getBoolean("survival-only",true);
        auditMetrics=getConfig().getBoolean("audit.enabled",true)?Metrics.AUDIT:Set.of();
        try {
            java.nio.file.Files.createDirectories(getDataFolder().toPath());
            store=new StatsStore(getDataFolder().toPath().resolve("stats.db"),Math.max(1,getConfig().getInt("flush-seconds",10)),getLogger(),Clock.systemUTC(),
                    getConfig().getInt("audit.cleanup-interval-days",1),getConfig().getInt("audit.retention-days",30));
        } catch(Exception e) {getLogger().log(java.util.logging.Level.SEVERE,"Unable to initialize stats database",e);getServer().getPluginManager().disablePlugin(this);return;}
        activity=new Activity(this);
        getServer().getPluginManager().registerEvents(activity,this);
        advanced=new AdvancedActivity(this);
        getServer().getPluginManager().registerEvents(advanced,this);
        getServer().getOnlinePlayers().forEach(advanced::start);
        var cmd=Objects.requireNonNull(getCommand("lvl_playerstatus"));
        cmd.setExecutor(this);cmd.setTabCompleter(this);
        getServer().getOnlinePlayers().forEach(p->activity.start(p,false));
        long ticks=Math.max(1,getConfig().getInt("sample-seconds",5))*20L;
        getServer().getScheduler().runTaskTimer(this,()->{activity.sampleAll();advanced.sampleAll();},ticks,ticks);
    }
    @Override public void onDisable(){if(activity!=null)activity.sampleAll();if(advanced!=null)advanced.sampleAll();if(store!=null)store.close();}
    boolean eligible(Player p){return !survivalOnly||p.getGameMode()==GameMode.SURVIVAL;}
    void identify(Player p){store.identify(p.getUniqueId(),p.getName());}
    void add(UUID id,String metric,long n){
        int separator=metric.indexOf(':');String base=separator<0?metric:metric.substring(0,separator);
        if(!disabled.contains(base))store.add(id,metric,n);
    }
    void unique(Player p,String metric,String identity){
        if(eligible(p)&&!disabled.contains(metric))store.add(p.getUniqueId(),"@"+metric+":"+identity,1);
    }
    void count(Player p,String metric,String detail,long n){
        if(!eligible(p))return;
        add(p.getUniqueId(),metric,n);
        if(detail!=null)add(p.getUniqueId(),metric+":"+Metrics.normalize(detail),n);
    }
    void record(Player p,String metric,Location loc,String description,String detail){
        if(!eligible(p))return;travel(p,metric,loc,description,detail);
    }
    void travel(Player p,String metric,Location loc,String description,String detail){
        if(disabled.contains(metric))return;
        UUID id=p.getUniqueId();add(id,metric,1);
        if(detail!=null)add(id,metric+":"+Metrics.normalize(detail),1);
        auditOnly(p,metric,loc,description);
    }
    void auditOnly(Player p,String metric,Location loc,String description){
        if(!disabled.contains(metric)&&auditMetrics.contains(metric)&&loc.getWorld()!=null)
            store.audit(new StatsStore.Audit(p.getUniqueId(),System.currentTimeMillis(),metric,loc.getWorld().getUID().toString(),loc.getWorld().getName(),loc.getBlockX(),loc.getBlockY(),loc.getBlockZ(),description));
    }
    /** Recent location history, trusted bridge only; await off server thread. */
    public CompletableFuture<String> finderPlayerStatusAudit(String request){
        try{
            if(request==null||request.length()>4096)throw new IllegalArgumentException("Invalid request");
            var q=JsonParser.parseString(request).getAsJsonObject();
            String player=q.get("player").getAsString(),metric=Metrics.normalize(q.get("metric").getAsString());
            if(player.isBlank()||player.length()>64||!Metrics.AUDIT.contains(metric))throw new IllegalArgumentException("Invalid audit request");
            int limit=q.has("limit")?Math.max(1,Math.min(100,q.get("limit").getAsInt())):20;
            long before=q.has("before")?q.get("before").getAsLong():Long.MAX_VALUE;
            return store.queryAudit(player,metric,limit,before).thenApply(page->{
                var out=new JsonObject();out.addProperty("protocol",1);out.addProperty("serverId",serverId);out.addProperty("found",page!=null);
                if(page!=null){out.addProperty("name",page.name());out.addProperty("uuid",page.uuid().toString());out.add("events",gson.toJsonTree(page.events()));}
                return gson.toJson(out);
            });
        }catch(RuntimeException e){return CompletableFuture.failedFuture(e);}
    }
    /** Trusted server plugin integration; call only for confirmed, deduplicated transactions.
     * Amounts are integer minor units of a single configured currency (e.g. cents).
     * No Vault balance polling or inference of transactions.
     */
    public void recordEconomyTransaction(UUID player,String name,long earned,long spent,long balance,boolean trade){
        Objects.requireNonNull(player);Objects.requireNonNull(name);
        if(earned<0||spent<0||balance<0)throw new IllegalArgumentException("Expected non-negative minor units");
        store.identify(player,name);add(player,"moneyearned",earned);add(player,"moneyspent",spent);add(player,"maxbalance",balance);
        if(trade)add(player,"transactions",1);
    }
    /** Trusted brewing integration; count finished potions only when brewer attribution is known. */
    public void recordBrewing(UUID player,String name,String potion,long count){
        Objects.requireNonNull(player);Objects.requireNonNull(name);Objects.requireNonNull(potion);
        if(count<=0||!potion.matches("[a-z0-9_.:-]{1,128}"))throw new IllegalArgumentException("Invalid brew");
        store.identify(player,name);add(player,"brew",count);add(player,"brew:"+potion,count);
    }
    record Range(LocalDate from,LocalDate to){}
    private Range range(String period){
        LocalDate now=LocalDate.now(ZoneOffset.UTC);
        return switch(period){
            case "all" -> new Range(LocalDate.of(1970,1,1),now);
            case "today" -> new Range(now,now);
            case "week" -> new Range(now.minusDays(6),now);
            case "month" -> new Range(now.minusDays(29),now);
            default -> throw new IllegalArgumentException("Unknown period");
        };
    }

    /** Read one panel view. The future completes on the SQLite worker. */
    public CompletableFuture<String> finderPlayerStatusPanel(String request) {
        try {
            if (request == null || request.length() > 8192) throw new IllegalArgumentException("Invalid request");
            var json = JsonParser.parseString(request).getAsJsonObject();
            String action = PanelQueries.string(json, "action", "", 16);
            if ("capabilities".equals(action)) {
                var result = panelHeader();
                result.add("metrics", gson.toJsonTree(Metrics.KEYS));
                result.add("auditMetrics", gson.toJsonTree(auditMetrics));
                result.addProperty("comparison", true);
                result.addProperty("auditManagement", true);
                result.addProperty("auditFilters", true);
                result.addProperty("mapAudit", !auditMetrics.isEmpty());
                result.addProperty("comparisonLimit", 40);
                return CompletableFuture.completedFuture(gson.toJson(result));
            }
            if (action.equals("audit-map")) {
                return store.mapAudit(PanelQueries.mapAudit(json, auditMetrics)).thenApply(this::panelPayload);
            }
            var management = switch (action) {
                case "audit-policy" -> store.auditPolicy(null, null);
                case "audit-config" -> store.auditPolicy(PanelQueries.days(json, "intervalDays"), PanelQueries.days(json, "retentionDays"));
                case "audit-delete" -> {
                    String metric = PanelQueries.string(json, "metric", "", 32);
                    boolean all = json.has("all") && json.get("all").isJsonPrimitive()
                            && json.getAsJsonPrimitive("all").isBoolean() && json.get("all").getAsBoolean();
                    if (!metric.isEmpty() && !Metrics.AUDIT.contains(metric)) throw new IllegalArgumentException("Invalid audit type");
                    if (all && json.has("players")) throw new IllegalArgumentException("Choose all players or explicit UUIDs");
                    yield store.deleteAudit(all ? Set.of() : PanelQueries.players(json, false), all, metric);
                }
                case "audit-prune" -> store.cleanupAudit(PanelQueries.days(json, "keepDays"), Set.of());
                default -> null;
            };
            if (management != null) return management.thenApply(this::panelPayload);
            String period = json.get("period").getAsString();
            Range dates = range(period);
            if (action.equals("compare")) {
                return store.compare(PanelQueries.comparison(json, dates.from(), dates.to(), disabled)).thenApply(this::panelPayload);
            }
            return store.panelQuery(PanelQueries.request(json, dates.from(), dates.to(), disabled, auditMetrics))
                    .thenApply(data -> {
                        var result = panelHeader();
                        result.addProperty("period", period);
                        result.addProperty("from", dates.from().toString());
                        result.addProperty("to", dates.to().toString());
                        data.entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
                        return gson.toJson(result);
                    });
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    /** Report the sampled AFK state on the server thread. */
    public Boolean finderPlayerStatusAfk(UUID id) {
        return Bukkit.isPrimaryThread() && activity != null ? activity.isAfk(id) : null;
    }

    private String panelPayload(JsonObject data) {
        var result = panelHeader();
        data.entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
        return gson.toJson(result);
    }

    private JsonObject panelHeader() {
        var result = new JsonObject();
        result.addProperty("protocol", 2);
        result.addProperty("serverId", serverId);
        result.addProperty("survivalOnly", survivalOnly);
        result.add("disabledMetrics", gson.toJsonTree(disabled));
        result.add("externalProviderMetrics", gson.toJsonTree(List.of("brew", "moneyearned", "moneyspent", "transactions", "maxbalance")));
        return result;
    }
    /**
     * Read-only bridge contract. Call from any thread, await ONLY off the server thread.
     * Request: {"player":"UUID or name","metric":"all","period":"all"}
     */
    public CompletableFuture<String> finderPlayerStatus(String request){
        try {
            if(request==null||request.length()>4096)throw new IllegalArgumentException("Invalid request");
            JsonObject q=JsonParser.parseString(request).getAsJsonObject();
            String player=q.get("player").getAsString();
            if(player.length()>64||player.isBlank())throw new IllegalArgumentException("Invalid player");
            String metric=q.has("metric")?Metrics.normalize(q.get("metric").getAsString()):"all";
            String period=q.has("period")?Metrics.normalize(q.get("period").getAsString()):"all";
            String detail=q.has("detail")?Metrics.normalize(q.get("detail").getAsString()):null;
            if(!metric.equals("all")&&!Metrics.KEYS.contains(metric))throw new IllegalArgumentException("Unknown metric");
            if(detail!=null&&!detail.matches("[a-z0-9_.:-]{1,128}"))throw new IllegalArgumentException("Invalid detail");
            if(detail!=null&&(metric.equals("all")||metric.equals("kd")||metric.equals("accuracy")))throw new IllegalArgumentException("Detail not supported");
            Range r=range(period);
            return store.query(player,r.from(),r.to()).thenApply(s->{
                JsonObject out=new JsonObject();out.addProperty("protocol",1);out.addProperty("serverId",serverId);out.addProperty("period",period);
                out.addProperty("from",r.from().toString());out.addProperty("to",r.to().toString());
                if(s==null){out.addProperty("found",false);return gson.toJson(out);}
                out.addProperty("found",true);out.addProperty("uuid",s.uuid().toString());out.addProperty("name",s.name());
                JsonObject values=new JsonObject();
                if(metric.equals("all")){
                    for(String key:Metrics.KEYS)if(!key.equals("kd")&&!key.equals("accuracy"))values.addProperty(key,s.values().getOrDefault(key,0L));
                    s.values().forEach(values::addProperty);
                } else if(!metric.equals("kd")&&!metric.equals("accuracy")){
                    String key=detail==null?metric:metric+":"+detail;
                    values.addProperty(key,s.values().getOrDefault(key,0L));
                    if(detail==null)s.values().forEach((k,v)->{if(k.startsWith(metric+":"))values.addProperty(k,v);});
                }
                if(metric.equals("all")||metric.equals("accuracy"))values.addProperty("accuracy",100.0*s.values().getOrDefault("arrowhit",0L)/Math.max(1,s.values().getOrDefault("arrowshot",0L)));
                if(metric.equals("all")||metric.equals("kd"))values.addProperty("kd",s.values().getOrDefault("kill",0L)/(double)Math.max(1,s.values().getOrDefault("death",0L)));
                out.add("stats",values);
                JsonArray external=new JsonArray();for(String key:List.of("brew","moneyearned","moneyspent","transactions","maxbalance"))external.add(key);
                out.add("externalProviderMetrics",external);
                JsonArray excluded=new JsonArray();disabled.stream().sorted().forEach(excluded::add);out.add("disabledMetrics",excluded);return gson.toJson(out);
            });
        }catch(RuntimeException e){return CompletableFuture.failedFuture(e);}
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args){
        if(args.length==0||args[0].equalsIgnoreCase("help")){
            sender.sendMessage("/lvl_PlayerStatus <metric|all> [player] [detail] [all|today|week|month]");
            sender.sendMessage("/lvlps history <player> <metric> [limit] (audit permission)");
            sender.sendMessage("Metrics: "+String.join(", ",Metrics.KEYS));return true;
        }
        String metric=Metrics.normalize(args[0]);
        if(metric.equals("history")){
            if(!sender.hasPermission("lvlplayerstatus.audit")){sender.sendMessage("No permission.");return true;}
            if(args.length<3||args.length>4){sender.sendMessage("/lvlps history <player> <metric> [limit]");return true;}
            JsonObject request=new JsonObject();request.addProperty("player",args[1]);request.addProperty("metric",args[2]);
            try{if(args.length==4)request.addProperty("limit",Integer.parseInt(args[3]));}catch(NumberFormatException e){sender.sendMessage("Invalid limit.");return true;}
            finderPlayerStatusAudit(request.toString()).whenComplete((json,error)->{
                if(!isEnabled())return;
                getServer().getScheduler().runTask(this,()->{
                    if(error!=null){sender.sendMessage("Audit unavailable.");return;}
                    var reply=JsonParser.parseString(json).getAsJsonObject();
                    if(!reply.get("found").getAsBoolean()){sender.sendMessage("Player not found.");return;}
                    sender.sendMessage("History: "+reply.get("name").getAsString());
                    for(var row:reply.getAsJsonArray("events")){
                        var e=row.getAsJsonObject();
                        sender.sendMessage(Instant.ofEpochMilli(e.get("time").getAsLong())+" "+e.get("worldName").getAsString()+" "+e.get("x").getAsInt()+","+e.get("y").getAsInt()+","+e.get("z").getAsInt()+" "+e.get("detail").getAsString());
                    }
                });
            });return true;
        }
        if(!metric.equals("all")&&!Metrics.KEYS.contains(metric)){sender.sendMessage("Unknown metric. Use /lvl_PlayerStatus help");return true;}
        String player=args.length>1?args[1]:sender instanceof Player p?p.getUniqueId().toString():null;
        if(player==null){sender.sendMessage("Specify a player name or UUID.");return true;}
        if(sender instanceof Player p&&!player.equalsIgnoreCase(p.getName())&&!player.equalsIgnoreCase(p.getUniqueId().toString())&&!sender.hasPermission("lvlplayerstatus.others")){sender.sendMessage("No permission.");return true;}
        JsonObject q=new JsonObject();q.addProperty("player",player);q.addProperty("metric",metric);
        if(args.length>4){sender.sendMessage("Too many arguments.");return true;}
        if(args.length>2){
            String a=Metrics.normalize(args[2]);
            if(List.of("all","today","week","month").contains(a))q.addProperty("period",a);
            else q.addProperty("detail",a);
        }
        if(args.length>3)q.addProperty("period",Metrics.normalize(args[3]));
        finderPlayerStatus(q.toString()).whenComplete((json,error)->{
            if(!isEnabled())return;
            getServer().getScheduler().runTask(this,()->{
                if(error!=null){sender.sendMessage("Stats unavailable: "+(error.getCause()==null?error.getMessage():error.getCause().getMessage()));return;}
                JsonObject result=JsonParser.parseString(json).getAsJsonObject();
                if(!result.get("found").getAsBoolean()){sender.sendMessage("Player not found.");return;}
                sender.sendMessage("Stats: "+result.get("name").getAsString()+" ("+result.get("period").getAsString()+")");
                var entries=result.getAsJsonObject("stats").entrySet();
                int shown=0;
                for(var e:entries){
                    if(metric.equals("all")&&e.getKey().contains(":"))continue;
                    if(shown++>=(metric.equals("all")?Metrics.KEYS.size():40)){sender.sendMessage("More details: query individual metric and detail.");break;}
                    sender.sendMessage(e.getKey()+": "+e.getValue().getAsString());
                }
            });
        });return true;
    }
    @Override public List<String> onTabComplete(CommandSender sender,Command cmd,String alias,String[] args){
        List<String> candidates=new ArrayList<>();
        if(args.length==1){candidates.addAll(Metrics.KEYS);candidates.add("all");candidates.add("help");if(sender.hasPermission("lvlplayerstatus.audit"))candidates.add("history");}
        else if(args.length==2){if(sender.hasPermission("lvlplayerstatus.others"))getServer().getOnlinePlayers().forEach(p->candidates.add(p.getName()));else if(sender instanceof Player p)candidates.add(p.getName());}
        else if(args.length==3&&args[0].equalsIgnoreCase("history")){if(sender.hasPermission("lvlplayerstatus.audit"))candidates.addAll(Metrics.AUDIT);}
        else if(args.length==3||args.length==4)candidates.addAll(List.of("all","today","week","month"));
        String prefix=Metrics.normalize(args[args.length-1]);return candidates.stream().filter(s->Metrics.normalize(s).startsWith(prefix)).sorted().toList();
    }
}
