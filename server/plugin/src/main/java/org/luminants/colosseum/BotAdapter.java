package org.luminants.colosseum;

import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.entity.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import java.util.*;

/** Test-scope physical opponent. Mannequin is a LivingEntity, never a Player. */
final class BotAdapter {
    private final MatchEngine engine;
    private final Colosseum plugin;
    BotAdapter(MatchEngine engine,Colosseum plugin){this.engine=engine;this.plugin=plugin;}
    int side(MatchEngine.Match m){for(int i=0;i<2;i++)if(m.participants[i].synthetic())return i;return -1;}
    void spawn(MatchEngine.Match m){
        int side=side(m);
        if(!m.test||side<0)throw new IllegalArgumentException("test bot scope");
        remove(m);
        String behavior=m.participants[side].behavior();
        if(!Set.of("basic","passive").contains(behavior))return;
        Location loc=plugin.arenas.worlds.spawn(m.slot.mode(),m.slot.world(),side);
        Mannequin entity=m.slot.world().spawn(loc,Mannequin.class,bot->{
            bot.setImmovable(false);bot.setGravity(true);bot.setPersistent(false);
            bot.setCustomNameVisible(true);bot.customName(net.kyori.adventure.text.Component.text("Luminants • Test bot"));
            bot.setHealth(20);
            if(!Set.of("sumo","boxing").contains(m.slot.mode()))bot.getEquipment().setItemInMainHand(new ItemStack(Material.DIAMOND_SWORD));
        });
        m.bot=entity;m.nextBotAttack=0;
    }
    void remove(MatchEngine.Match m){if(m.bot!=null){m.bot.remove();m.bot=null;}}
    boolean damage(EntityDamageEvent event){
        for(var m:engine.matches.values())if(m.bot==event.getEntity()){
            int side=side(m);
            if(!m.active||!m.test||side<0){event.setCancelled(true);return true;}
            if(event instanceof EntityDamageByEntityEvent hit){
                Player p=hit.getDamager() instanceof Player a?a:hit.getDamager() instanceof Projectile pr&&pr.getShooter() instanceof Player a?a:null;
                if(p==null||m.side(p)!=1-side){event.setCancelled(true);return true;}
                if(m.slot.mode().equals("boxing")){
                    event.setDamage(0);if(m.series.hit(1-side))engine.round(m,1-side);return true;
                }
            }
            if(m.slot.mode().equals("sumo")){
                event.setDamage(0);
                if(event instanceof EntityDamageByEntityEvent hit){
                    Vector push=m.bot.getLocation().toVector().subtract(hit.getDamager().getLocation().toVector()).setY(0);
                    if(push.lengthSquared()>.01)m.bot.setVelocity(push.normalize().multiply(.55).setY(.28));
                }
                return true;
            }
            if(event.getFinalDamage()>=m.bot.getHealth()){event.setCancelled(true);engine.round(m,1-side);}
            return true;
        }
        return false;
    }
    void tick(MatchEngine.Match m,long elapsed){
        if(!m.test)return;
        int side=side(m);if(side<0)return;
        String behavior=m.participants[side].behavior();
        if(Set.of("forfeit","disconnect").contains(behavior)){
            if(elapsed<3000)return;
            m.active=false;m.terminal=true;m.pending=true;UUID event=UUID.randomUUID();
            plugin.submit(()->{
                plugin.api.post(m.path("disconnect"),Map.of("playerId",m.participants[side].id(),"reason",behavior.equals("forfeit")?"PLAYER_FORFEITED":"PLAYER_DISCONNECTED","eventId",event));
                plugin.main(()->{m.pending=false;engine.broadcast(m,"finished",Map.of("winnerId",m.participants[1-side].id()));});
            },()->m.pending=false);
            return;
        }
        if(m.bot==null||!m.bot.isValid()){engine.fail(m);return;}
        if(GameModeRules.forMode(m.slot.mode()).lost(m.bot.getLocation())){engine.round(m,1-side);return;}
        Player target=m.players[1-side];if(target==null||!target.isOnline())return;
        if(!behavior.equals("basic"))return;
        Vector delta=target.getLocation().toVector().subtract(m.bot.getLocation().toVector());
        double distance=delta.length();
        if(distance>2.6&&distance<64){
            Vector movement=delta.clone().setY(0);
            if(movement.lengthSquared()>.01){movement.normalize().multiply(.22);movement.setY(m.bot.getVelocity().getY());m.bot.setVelocity(movement);}
        }else if(distance<=2.6&&elapsed>=m.nextBotAttack){
            m.nextBotAttack=elapsed+900;
            if(m.slot.mode().equals("boxing")){
                if(m.series.hit(side))engine.round(m,side);
            }else if(m.slot.mode().equals("sumo")){
                Vector push=delta.clone().setY(0);
                if(push.lengthSquared()>.01)target.setVelocity(push.normalize().multiply(.55).setY(.28));
            }else target.damage(3,m.bot);
        }
    }
}
