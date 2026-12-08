package org.luminants.colosseum;

import org.bukkit.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;

interface GameModeRules {
    static GameModeRules forMode(String id){
        return switch(id){
            case "sumo" -> new SumoRules();
            case "boxing" -> new BoxingRules();
            case "vanilla_end_game" -> new VanillaRules();
            case "uhc" -> new UhcRules();
            case "pot_nodebuff" -> new PotRules();
            default -> throw new IllegalArgumentException("Unknown mode");
        };
    }
    default void equip(Player p,FileConfiguration cfg){}
    default boolean hit(Series series,int side,EntityDamageEvent e){return false;}
    default boolean damage(EntityDamageEvent e,Player p){
        if(e.getFinalDamage()>=p.getHealth()){e.setCancelled(true);return true;}return false;
    }
    default boolean lost(Location loc){return false;}
}
final class SumoRules implements GameModeRules {
    @Override public boolean damage(EntityDamageEvent e,Player p){e.setDamage(0);return false;}
    @Override public boolean lost(Location loc){return loc.getY()<79;}
}
final class BoxingRules implements GameModeRules {
    @Override public boolean hit(Series s,int side,EntityDamageEvent e){
        // Cancelled or zero-strength damage is not a legitimate scored hit.
        if(e.isCancelled()||e.getDamage()<=0)return false;
        e.setDamage(0);
        return s.hit(side);
    }
    @Override public boolean damage(EntityDamageEvent e,Player p){e.setDamage(0);return false;}
}
abstract class CombatRules implements GameModeRules {
    abstract String id();
    abstract Material sword();
    @Override public void equip(Player p,FileConfiguration cfg){
        String prefix="kits."+id()+".";
        Material weapon=Material.matchMaterial(cfg.getString(prefix+"weapon",sword().name()));
        if(weapon==null||!weapon.isItem())throw new IllegalArgumentException("invalid kit weapon");
        p.getInventory().addItem(new ItemStack(weapon),new ItemStack(Material.COOKED_BEEF,Math.clamp(cfg.getInt(prefix+"food",16),1,64)));
        var armor=cfg.getStringList(prefix+"armor");
        if(armor.isEmpty())armor=java.util.List.of("DIAMOND_BOOTS","DIAMOND_LEGGINGS","DIAMOND_CHESTPLATE","DIAMOND_HELMET");
        if(armor.size()!=4)throw new IllegalArgumentException("kit armor requires four slots");
        ItemStack[] items=new ItemStack[4];String[] suffix={"_BOOTS","_LEGGINGS","_CHESTPLATE","_HELMET"};
        for(int i=0;i<4;i++){Material material=Material.matchMaterial(armor.get(i));if(material==null||!material.name().endsWith(suffix[i]))throw new IllegalArgumentException("invalid armor slot");items[i]=new ItemStack(material);}
        p.getInventory().setArmorContents(items);
    }
}
final class VanillaRules extends CombatRules {
    String id(){return "vanilla_end_game";}
    Material sword(){return Material.NETHERITE_SWORD;}
}
final class UhcRules extends CombatRules {
    String id(){return "uhc";}
    Material sword(){return Material.DIAMOND_SWORD;}
    @Override public void equip(Player p,FileConfiguration cfg){
        super.equip(p,cfg);p.getInventory().addItem(new ItemStack(Material.GOLDEN_APPLE,Math.clamp(cfg.getInt("kits.uhc.golden-apples",4),1,64)));
    }
}
final class PotRules extends CombatRules {
    String id(){return "pot_nodebuff";}
    Material sword(){return Material.DIAMOND_SWORD;}
    @Override public void equip(Player p,FileConfiguration cfg){
        super.equip(p,cfg);
        for(int i=0;i<Math.clamp(cfg.getInt("kits.pot_nodebuff.potions",12),0,24);i++){
            ItemStack item=new ItemStack(Material.SPLASH_POTION);var meta=(PotionMeta)item.getItemMeta();meta.setBasePotionType(PotionType.STRONG_HEALING);item.setItemMeta(meta);p.getInventory().addItem(item);
        }
    }
}
