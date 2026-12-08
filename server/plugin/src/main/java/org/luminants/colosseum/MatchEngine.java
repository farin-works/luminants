package org.luminants.colosseum;
import com.google.gson.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.block.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class MatchEngine implements Listener {
    private final Colosseum plugin;
    final Map<UUID,Match> matches=new HashMap<>();
    private final BotAdapter bots;
    MatchEngine(Colosseum plugin){this.plugin=plugin;this.bots=new BotAdapter(this,plugin);}
    private GameModeRules rules(Match m){return GameModeRules.forMode(m.slot.mode());}
    record Participant(UUID id,UUID ely,boolean synthetic,String behavior) {}
    static final class Match {
        final UUID id; final Colosseum.Slot slot; final Participant[] participants; final Player[] players=new Player[2];
        final Series series; final boolean[] admitted=new boolean[2]; final boolean test; String status; boolean active, terminal, pending; long seq, started, nextBotAttack; int sumoFalls; boolean sumoFallScheduled; org.bukkit.entity.Mannequin bot;
        Match(UUID id,Colosseum.Slot slot,Participant[] participants,int bestOf,String status,boolean test){this.test=test;this.id=id;this.slot=slot;this.participants=participants;this.series=new Series(bestOf);this.status=status;}
        int side(Player p){for(int i=0;i<2;i++) if(players[i]==p)return i;return -1;}
        String path(String suffix){return "matches/"+id+"/"+suffix;}
    }
    void reconcile(JsonArray items){
        Set<UUID> seen=new HashSet<>();
        for(var element:items){
            var a=element.getAsJsonObject();UUID id=uuid(a,"matchId");seen.add(id);
            var existing=matches.get(id);
            if(existing!=null){existing.status=a.get("status").getAsString();admitSynthetic(existing);if(existing.status.equals("WAITING_FOR_PLAYERS"))start(existing);continue;}
            var slot=plugin.slots.get(a.get("arenaName").getAsString());
            if(slot==null||!slot.id().equals(uuid(a,"arenaId"))||matches.values().stream().anyMatch(m->m.slot==slot))continue;
            var p=a.getAsJsonArray("participants");if(p.size()!=2)continue;
            Participant[] ps=new Participant[2];
            for(int i=0;i<2;i++){var x=p.get(i).getAsJsonObject();ps[i]=new Participant(uuid(x,"playerId"),x.has("elyUuid")&&!x.get("elyUuid").isJsonNull()?uuid(x,"elyUuid"):null,x.has("synthetic")&&x.get("synthetic").getAsBoolean(),x.has("behavior")&&!x.get("behavior").isJsonNull()?x.get("behavior").getAsString():"passive");}
            boolean test=a.has("testMatch")&&a.get("testMatch").getAsBoolean();
            if(test!=slot.name().startsWith("test-") || (test?(ps[0].synthetic==ps[1].synthetic):(ps[0].synthetic||ps[1].synthetic)))continue;
            var m=new Match(id,slot,ps,a.get("bestOf").getAsInt(),a.get("status").getAsString(),test);matches.put(id,m);
            admitSynthetic(m);
            if(m.status.equals("PLAYING"))fail(m);
        }
        for(var m:List.copyOf(matches.values()))if(!seen.contains(m.id)&&!m.pending)plugin.arenas.cleanup(m);
    }
    static UUID uuid(JsonObject j,String key){return UUID.fromString(j.get(key).getAsString());}
    void message(String channel,Player p,byte[] bytes){
        if(!Colosseum.CHANNEL.equals(channel)||p.getWorld()!=plugin.quarantine.getWorld()||bytes.length>8192||bytes.length==0||!plugin.initialized||plugin.persistenceFailed||!ConnectionSecurity.verified(p))return;
        try{
            var j=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject();
            if(j.get("v").getAsInt()!=1||!j.get("type").getAsString().equals("permit"))return;
            Match m=matches.get(uuid(j,"matchId"));if(m==null||m.terminal||!m.status.equals("WAITING_FOR_PLAYERS"))return;
            UUID id=uuid(j,"playerId");int index=-1;
            for(int i=0;i<2;i++)if(!m.participants[i].synthetic&&m.participants[i].id.equals(id)&&p.getUniqueId().equals(m.participants[i].ely))index=i;
            if(index<0||m.players[index]!=null||match(p)!=null||!plugin.getServer().getOnlineMode())return;
            final int side=index;String token=j.get("token").getAsString();if(token.length()>256)return;
            m.players[side]=p;UUID peer=p.getUniqueId();
            plugin.submit(()->{
                var result=plugin.api.post(m.path("verify-permit"),Map.of("playerId",id,"token",token));
                if(!result.get("verified").getAsBoolean()||!uuid(result,"elyUuid").equals(peer)||!uuid(result,"playerId").equals(id))throw new IllegalStateException("identity mismatch");
                plugin.main(()->{
                    if(plugin.persistenceFailed||!p.isOnline()||m.terminal||matches.get(m.id)!=m||!ConnectionSecurity.verified(p)){fail(m);return;}
                    plugin.callbacks.enqueue(List.of(PendingEvents.Event.of(m.path("player-connected"),Map.of("playerId",id,"eventId",UUID.randomUUID()))),()->{
                        if(plugin.persistenceFailed||!p.isOnline()||m.terminal||matches.get(m.id)!=m||!ConnectionSecurity.verified(p)){fail(m);return;}
                        m.admitted[side]=true;
                        try{equip(m,side);}catch(RuntimeException e){fail(m);return;}
                        if(m.admitted[1-side])start(m);
                    },()->{m.players[side]=null;p.kick(net.kyori.adventure.text.Component.text("Match authorization failed"));});
                });
            },()->{m.players[side]=null;p.kick(net.kyori.adventure.text.Component.text("Match authorization failed"));});
        }catch(RuntimeException ignored){}
    }
    void admitSynthetic(Match m){
        if(plugin.persistenceFailed||!m.test||!m.status.equals("WAITING_FOR_PLAYERS")||m.pending||m.terminal)return;
        for(int i=0;i<2;i++)if(m.participants[i].synthetic&&!m.admitted[i]){
            final int side=i; m.pending=true;UUID event=UUID.randomUUID();
            plugin.callbacks.enqueue(List.of(PendingEvents.Event.of(m.path("player-connected"),Map.of("playerId",m.participants[side].id,"eventId",event))),()->{m.pending=false;m.admitted[side]=true;if(m.admitted[1-side])start(m);},()->{m.pending=false;fail(m);});
        }
    }
    void start(Match m){if(plugin.persistenceFailed||m.pending||m.active||m.terminal||!m.admitted[0]||!m.admitted[1])return;if(missing(m)){fail(m);return;}m.pending=true;
        plugin.callbacks.enqueue(List.of(PendingEvents.Event.of(m.path("start"),null)),()->{m.pending=false;if(m.terminal)return;m.active=true;if(resolveMissing(m))return;try{if(m.test)bots.spawn(m);}catch(RuntimeException e){fail(m);return;}m.started=System.currentTimeMillis();broadcast(m,"state",Map.of("state","PLAYING","scoreA",0,"scoreB",0));},()->{m.pending=false;fail(m);});
    }
    void equip(Match m,int side){
        Player p=m.players[side];if(p==null)return;
        p.getInventory().clear();p.setGameMode(GameMode.SURVIVAL);p.setHealth(20);p.setFoodLevel(20);p.setFireTicks(0);p.setFallDistance(0);
        for(var effect:p.getActivePotionEffects())p.removePotionEffect(effect.getType());
        if(!p.teleport(plugin.arenas.worlds.spawn(m.slot.mode(),m.slot.world(),side)))throw new IllegalStateException("spawn teleport failed");
        rules(m).equip(p,plugin.getConfig());
    }
    void broadcast(Match m,String type,Map<String,?> data){
        var j=new JsonObject();j.addProperty("v",1);j.addProperty("type",type);j.addProperty("matchId",m.id.toString());j.addProperty("seq",++m.seq);j.addProperty("playerAId",m.participants[0].id.toString());j.addProperty("playerBId",m.participants[1].id.toString());
        data.forEach((k,v)->j.add(k,new Gson().toJsonTree(v)));
        byte[] bytes=j.toString().getBytes(StandardCharsets.UTF_8);
        for(Player p:m.players)if(p!=null&&p.isOnline())p.sendPluginMessage(plugin,Colosseum.CHANNEL,bytes);
    }
    void round(Match m,int winner){
        if(!m.active||m.pending||m.terminal)return;m.active=false;m.pending=true;
        boolean boxing=m.slot.mode().equals("boxing");
        int hitsA=m.series.hits(0),hitsB=m.series.hits(1);
        boolean done=m.series.round(winner);UUID event=UUID.randomUUID(),finish=UUID.randomUUID();
        var scores=Map.of("winnerId",m.participants[winner].id,"scoreA",boxing?hitsA:m.series.score(0),"scoreB",boxing?hitsB:m.series.score(1));
        var events=new ArrayList<PendingEvents.Event>();
        events.add(PendingEvents.Event.of(m.path("events"),Map.of("eventId",event,"type","match.round_finished","data",scores)));
        if(done)events.add(PendingEvents.Event.of(m.path("finish"),Map.of("winnerId",m.participants[winner].id,"reason","NORMAL","eventId",finish)));
        plugin.callbacks.enqueue(events,()->{
            m.pending=false;broadcast(m,"round_finished",scores);
            if(done){m.terminal=true;bots.remove(m);broadcast(m,"finished",scores);}
            else if(!m.terminal){if(resolveMissing(m))return;try{equip(m,0);equip(m,1);if(m.test)bots.spawn(m);m.active=true;}catch(RuntimeException e){fail(m);}}
        },()->{m.pending=false;fail(m);});
    }
    void sumoFall(Match m,int side){
        if(!m.active||m.pending||m.terminal||!m.slot.mode().equals("sumo"))return;
        m.sumoFalls|=1<<side;
        if(m.sumoFallScheduled)return;
        m.sumoFallScheduled=true;
        plugin.getServer().getScheduler().runTask(plugin,()->{
            m.sumoFallScheduled=false;
            int mask=m.sumoFalls;m.sumoFalls=0;
            if(!m.active||m.pending||m.terminal)return;
            for(int i=0;i<2;i++){
                var p=m.players[i];
                if(p!=null&&p.isOnline()&&rules(m).lost(p.getLocation()))mask|=1<<i;
                if(m.participants[i].synthetic&&m.bot!=null&&m.bot.isValid()&&rules(m).lost(m.bot.getLocation()))mask|=1<<i;
            }
            int winner=Series.fallWinner(mask);
            if(winner>=0)round(m,winner);
            else if(mask==3){
                m.active=false;
                try{equip(m,0);equip(m,1);if(m.test)bots.spawn(m);m.active=true;broadcast(m,"state",Map.of("state","PLAYING","scoreA",m.series.score(0),"scoreB",m.series.score(1)));}
                catch(RuntimeException e){fail(m);}
            }
        });
    }
    void boxingScore(Match m){if(m.slot.mode().equals("boxing"))broadcast(m,"score_updated",Map.of("scoreA",m.series.hits(0),"scoreB",m.series.hits(1)));}
    void disconnect(Match m,int side,String reason){
        if(m.terminal||m.pending)return;
        m.active=false;m.terminal=true;m.pending=true;bots.remove(m);
        plugin.callbacks.enqueue(List.of(PendingEvents.Event.of(m.path("disconnect"),Map.of("playerId",m.participants[side].id,"reason",reason,"eventId",UUID.randomUUID()))),
            ()->{m.pending=false;broadcast(m,"finished",Map.of("winnerId",m.participants[1-side].id));},()->m.pending=false);
    }
    void fail(Match m){if(m.terminal)return;m.terminal=true;m.active=false;m.pending=true;bots.remove(m);
        plugin.callbacks.enqueue(List.of(PendingEvents.Event.of(m.path("server-failure"),null)),()->m.pending=false,()->m.pending=false);
    }
    private boolean absent(Match m,int i){return !m.participants[i].synthetic&&(m.players[i]==null||!m.players[i].isOnline());}
    private boolean missing(Match m){return absent(m,0)||absent(m,1);}
    private boolean resolveMissing(Match m){
        boolean a=absent(m,0),b=absent(m,1);
        if(a&&b)fail(m);else if(a||b)disconnect(m,a?0:1,"PLAYER_DISCONNECTED");
        return a||b;
    }
    boolean admitted(Player p){Match m=match(p);return m!=null&&m.admitted[m.side(p)]&&!m.terminal;}
    void removeBot(Match m){bots.remove(m);}
    Match match(Player p){for(var m:matches.values())if(m.side(p)>=0)return m;return null;}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void spawn(io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent e){e.setSpawnLocation(plugin.quarantine.clone());}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void join(PlayerJoinEvent e){
        var p=e.getPlayer();p.setGameMode(GameMode.SPECTATOR);
        if(!ConnectionSecurity.verified(p)||!p.teleport(plugin.quarantine.clone())){p.kick(net.kyori.adventure.text.Component.text("Verified encrypted connection required"));return;}
        plugin.getServer().getScheduler().runTaskLater(plugin,()->{
            if(p.isOnline()&&!admitted(p))p.kick(net.kyori.adventure.text.Component.text("Match permit required"));
        },200);
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void spectate(com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent e){if(!admitted(e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void gamemode(PlayerGameModeChangeEvent e){if(!admitted(e.getPlayer())&&e.getNewGameMode()!=GameMode.SPECTATOR)e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void respawn(PlayerRespawnEvent e){if(!admitted(e.getPlayer()))e.setRespawnLocation(plugin.quarantine.clone());}
    @EventHandler public void inventory(org.bukkit.event.inventory.InventoryClickEvent e){if(e.getWhoClicked() instanceof Player p&&!admitted(p))e.setCancelled(true);}
    @EventHandler public void quit(PlayerQuitEvent e){
        Match m=match(e.getPlayer());if(m==null||m.terminal)return;
        int side=m.side(e.getPlayer());if(m.pending)return;if(!m.active){fail(m);return;}disconnect(m,side,"PLAYER_DISCONNECTED");
    }
    @EventHandler(ignoreCancelled=true,priority=EventPriority.HIGH) public void damage(EntityDamageEvent e){
        if(e instanceof EntityDamageByEntityEvent hit){
            Player attacker=hit.getDamager() instanceof Player p?p:hit.getDamager() instanceof org.bukkit.entity.Projectile pr&&pr.getShooter() instanceof Player p?p:null;
            if(attacker!=null&&!admitted(attacker)){e.setCancelled(true);return;}
        }
        if(bots.damage(e))return;
        if(!(e.getEntity() instanceof Player p))return;
        Match m=match(p);if(plugin.persistenceFailed||m==null||!m.active||p.getWorld()!=m.slot.world()){e.setCancelled(true);return;}
        int side=m.side(p);
        if(e instanceof EntityDamageByEntityEvent hit){
            Player attacker=hit.getDamager() instanceof Player a?a:hit.getDamager() instanceof org.bukkit.entity.Projectile projectile&&projectile.getShooter() instanceof Player a?a:null;
            if(hit.getDamager()==m.bot&&m.test){if(rules(m).damage(e,p))round(m,1-side);return;}
            if(attacker==null||m.side(attacker)!=1-side){e.setCancelled(true);return;}
            boolean won=rules(m).hit(m.series,1-side,e);boxingScore(m);if(won)round(m,1-side);
        }
        if(rules(m).damage(e,p))round(m,1-side);
    }
    @EventHandler(ignoreCancelled=true,priority=EventPriority.HIGHEST) public void move(PlayerMoveEvent e){
        Match m=match(e.getPlayer());
        if(m!=null&&m.active&&rules(m).lost(e.getTo()))sumoFall(m,m.side(e.getPlayer()));
        if(!admitted(e.getPlayer())&&(e.getFrom().getX()!=e.getTo().getX()||e.getFrom().getY()!=e.getTo().getY()||e.getFrom().getZ()!=e.getTo().getZ())){
            // PlayerTeleportEvent also extends PlayerMoveEvent. Preserve the
            // plugin's deliberate quarantine teleport during admission.
            boolean quarantineTeleport=e instanceof PlayerTeleportEvent teleport
                && teleport.getCause()==PlayerTeleportEvent.TeleportCause.PLUGIN
                && e.getTo().equals(plugin.quarantine);
            if(!quarantineTeleport)e.setCancelled(true);
        }
    }
    @EventHandler public void place(BlockPlaceEvent e){e.setCancelled(true);}
    @EventHandler public void breakBlock(BlockBreakEvent e){e.setCancelled(true);}
    @EventHandler public void drop(PlayerDropItemEvent e){e.setCancelled(true);}
    @EventHandler public void command(PlayerCommandPreprocessEvent e){if(!admitted(e.getPlayer())||!e.getPlayer().isOp())e.setCancelled(true);}
    void tick(){for(var m:matches.values())if(m.active){
        if(plugin.persistenceFailed){m.active=false;continue;}
        long elapsed=System.currentTimeMillis()-m.started;
        bots.tick(m,elapsed);
        if(elapsed>600000)fail(m);
    }}
    @EventHandler public void teleport(PlayerTeleportEvent e){
        Match m=match(e.getPlayer());
        if(e.getTo()==null)return;
        World target=e.getTo().getWorld();
        if(m!=null&&m.active&&target!=m.slot.world())e.setCancelled(true);
        if(!admitted(e.getPlayer())){
            if(!e.getTo().equals(plugin.quarantine)||e.getCause()!=PlayerTeleportEvent.TeleportCause.PLUGIN)e.setCancelled(true);
        }else if(target!=m.slot.world())e.setCancelled(true);
    }
    @EventHandler public void interact(PlayerInteractEvent e){Match m=match(e.getPlayer());if(m==null||!m.active)e.setCancelled(true);}
    @EventHandler public void pickup(EntityPickupItemEvent e){if(e.getEntity() instanceof Player p){Match m=match(p);if(m==null||!m.active)e.setCancelled(true);}}
}
