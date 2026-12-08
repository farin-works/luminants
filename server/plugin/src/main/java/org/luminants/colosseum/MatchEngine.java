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
        final Series series; final boolean[] admitted=new boolean[2]; final boolean test; String status; boolean active, terminal, pending; long seq, started, nextBotAttack; org.bukkit.entity.Mannequin bot;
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
        if(bytes.length>8192||bytes.length==0||!plugin.initialized)return;
        try{
            var j=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject();
            if(j.get("v").getAsInt()!=1||!j.get("type").getAsString().equals("permit"))return;
            Match m=matches.get(uuid(j,"matchId"));if(m==null||m.terminal||!m.status.equals("WAITING_FOR_PLAYERS"))return;
            UUID id=uuid(j,"playerId");int index=-1;
            for(int i=0;i<2;i++)if(m.participants[i].id.equals(id)&&p.getUniqueId().equals(m.participants[i].ely))index=i;
            if(index<0||m.players[index]!=null||match(p)!=null||!plugin.getServer().getOnlineMode())return;
            final int side=index;String token=j.get("token").getAsString();if(token.length()>256)return;
            m.players[side]=p;
            plugin.submit(()->{
                var result=plugin.api.post(m.path("verify-permit"),Map.of("playerId",id,"token",token));
                if(!result.get("verified").getAsBoolean()||!uuid(result,"elyUuid").equals(p.getUniqueId())||!uuid(result,"playerId").equals(id))throw new IllegalStateException("identity mismatch");
                plugin.api.postRetry(m.path("player-connected"),Map.of("playerId",id,"eventId",UUID.randomUUID()));
                plugin.main(()->{if(!p.isOnline()||m.terminal||matches.get(m.id)!=m){fail(m);return;}try{equip(m,side);}catch(RuntimeException e){fail(m);return;}m.admitted[side]=true;if(m.admitted[1-side])start(m);});
            },()->{m.players[side]=null;p.kick(net.kyori.adventure.text.Component.text("Match authorization failed"));});
        }catch(RuntimeException ignored){}
    }
    void admitSynthetic(Match m){
        if(!m.test||!m.status.equals("WAITING_FOR_PLAYERS")||m.pending||m.terminal)return;
        for(int i=0;i<2;i++)if(m.participants[i].synthetic&&!m.admitted[i]){
            final int side=i; m.pending=true;UUID event=UUID.randomUUID();
            plugin.submit(()->{plugin.api.post(m.path("player-connected"),Map.of("playerId",m.participants[side].id,"eventId",event));plugin.main(()->{m.pending=false;m.admitted[side]=true;if(m.admitted[1-side])start(m);});},()->{m.pending=false;fail(m);});
        }
    }
    void start(Match m){if(m.pending||m.active||m.terminal||!m.admitted[0]||!m.admitted[1])return;m.pending=true;
        plugin.submit(()->{plugin.api.post(m.path("start"),null);plugin.main(()->{m.pending=false;try{if(m.test)bots.spawn(m);}catch(RuntimeException e){fail(m);return;}m.active=true;m.started=System.currentTimeMillis();broadcast(m,"state",Map.of("state","PLAYING"));});},()->{m.pending=false;fail(m);});
    }
    void equip(Match m,int side){
        Player p=m.players[side];if(p==null)return;
        p.getInventory().clear();p.setGameMode(GameMode.SURVIVAL);p.setHealth(20);p.setFoodLevel(20);p.setFireTicks(0);p.setFallDistance(0);
        for(var effect:p.getActivePotionEffects())p.removePotionEffect(effect.getType());
        if(!p.teleport(plugin.arenas.worlds.spawn(m.slot.mode(),m.slot.world(),side)))throw new IllegalStateException("spawn teleport failed");
        rules(m).equip(p,plugin.getConfig());
    }
    void broadcast(Match m,String type,Map<String,?> data){
        var j=new JsonObject();j.addProperty("v",1);j.addProperty("type",type);j.addProperty("matchId",m.id.toString());j.addProperty("seq",++m.seq);
        data.forEach((k,v)->j.add(k,new Gson().toJsonTree(v)));
        byte[] bytes=j.toString().getBytes(StandardCharsets.UTF_8);
        for(Player p:m.players)if(p!=null&&p.isOnline())p.sendPluginMessage(plugin,Colosseum.CHANNEL,bytes);
    }
    void round(Match m,int winner){
        if(!m.active||m.pending||m.terminal)return;m.active=false;m.pending=true;
        boolean done=m.series.round(winner);UUID event=UUID.randomUUID(),finish=UUID.randomUUID();
        var scores=Map.of("winnerId",m.participants[winner].id,"scoreA",m.series.score(0),"scoreB",m.series.score(1));
        plugin.submit(()->{
            plugin.api.postRetry(m.path("events"),Map.of("eventId",event,"type","match.round_finished","data",scores));
            if(done)plugin.api.postRetry(m.path("finish"),Map.of("winnerId",m.participants[winner].id,"reason","NORMAL","eventId",finish));
            plugin.main(()->{m.pending=false;broadcast(m,"round_finished",scores);if(done){m.terminal=true;bots.remove(m);broadcast(m,"finished",scores);}else{try{equip(m,0);equip(m,1);if(m.test)bots.spawn(m);m.active=true;}catch(RuntimeException e){fail(m);}}});
        },()->{m.pending=false;fail(m);});
    }
    void fail(Match m){if(m.terminal)return;m.terminal=true;m.active=false;m.pending=true;bots.remove(m);
        plugin.submit(()->{plugin.api.post(m.path("server-failure"),null);plugin.main(()->m.pending=false);},()->m.pending=false);
    }
    void removeBot(Match m){bots.remove(m);}
    Match match(Player p){for(var m:matches.values())if(m.side(p)>=0)return m;return null;}
    @EventHandler public void join(PlayerJoinEvent e){
        var p=e.getPlayer();p.setGameMode(GameMode.SPECTATOR);
        p.teleport(plugin.getServer().getWorlds().getFirst().getSpawnLocation());
        plugin.getServer().getScheduler().runTaskLater(plugin,()->{
            if(p.isOnline()&&(match(p)==null||!match(p).admitted[match(p).side(p)]))p.kick(net.kyori.adventure.text.Component.text("Match permit required"));
        },200);
    }
    @EventHandler public void quit(PlayerQuitEvent e){
        Match m=match(e.getPlayer());if(m==null||m.terminal)return;
        int side=m.side(e.getPlayer());if(!m.active){fail(m);return;}m.active=false;m.terminal=true;m.pending=true;
        plugin.submit(()->{plugin.api.postRetry(m.path("disconnect"),Map.of("playerId",m.participants[side].id,"reason","PLAYER_DISCONNECTED","eventId",UUID.randomUUID()));plugin.main(()->m.pending=false);},()->m.pending=false);
    }
    @EventHandler public void damage(EntityDamageEvent e){
        if(bots.damage(e))return;
        if(!(e.getEntity() instanceof Player p))return;
        Match m=match(p);if(m==null||!m.active||p.getWorld()!=m.slot.world()){e.setCancelled(true);return;}
        int side=m.side(p);
        if(e instanceof EntityDamageByEntityEvent hit){
            Player attacker=hit.getDamager() instanceof Player a?a:hit.getDamager() instanceof org.bukkit.entity.Projectile projectile&&projectile.getShooter() instanceof Player a?a:null;
            if(hit.getDamager()==m.bot&&m.test){if(rules(m).damage(e,p))round(m,1-side);return;}
            if(attacker==null||m.side(attacker)!=1-side){e.setCancelled(true);return;}
            if(rules(m).hit(m.series,1-side,e))round(m,1-side);
        }
        if(rules(m).damage(e,p))round(m,1-side);
    }
    @EventHandler public void move(PlayerMoveEvent e){
        Match m=match(e.getPlayer());
        if(m!=null&&m.active&&rules(m).lost(e.getTo()))round(m,1-m.side(e.getPlayer()));
        if(m==null&&e.getPlayer().getWorld().getName().startsWith("colosseum_"))e.getPlayer().kick(net.kyori.adventure.text.Component.text("Match permit required"));
    }
    @EventHandler public void place(BlockPlaceEvent e){e.setCancelled(true);}
    @EventHandler public void breakBlock(BlockBreakEvent e){e.setCancelled(true);}
    @EventHandler public void drop(PlayerDropItemEvent e){e.setCancelled(true);}
    @EventHandler public void command(PlayerCommandPreprocessEvent e){if(!e.getPlayer().isOp())e.setCancelled(true);}
    void tick(){for(var m:matches.values())if(m.active){
        long elapsed=System.currentTimeMillis()-m.started;
        bots.tick(m,elapsed);
        if(elapsed>600000)fail(m);
    }}
    @EventHandler public void teleport(PlayerTeleportEvent e){
        Match m=match(e.getPlayer());
        if(e.getTo()==null)return;
        World target=e.getTo().getWorld();
        if(m!=null&&m.active&&target!=m.slot.world())e.setCancelled(true);
        if(target.getName().startsWith("colosseum_")&&(m==null||target!=m.slot.world()))e.setCancelled(true);
    }
    @EventHandler public void interact(PlayerInteractEvent e){Match m=match(e.getPlayer());if(m==null||!m.active)e.setCancelled(true);}
    @EventHandler public void pickup(EntityPickupItemEvent e){if(e.getEntity() instanceof Player p){Match m=match(p);if(m==null||!m.active)e.setCancelled(true);}}
}
