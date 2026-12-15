package org.luminants.colosseum;

import org.bukkit.*;
import java.nio.file.*;
import java.util.*;
import java.io.IOException;

final class WorldProvider {
    enum Kind { SUPERFLAT, SCHEMATIC, WORLD_TEMPLATE }
    private final Colosseum plugin;
    WorldProvider(Colosseum plugin){this.plugin=plugin;}
    Kind kind(String mode){return Kind.valueOf(plugin.getConfig().getString("maps."+mode+".type",mode.equals("sumo")?"SCHEMATIC":"SUPERFLAT"));}
    Path source(String mode,String fallback)throws IOException{
        Path root=plugin.getDataFolder().toPath().toRealPath();
        Path path=root.resolve(plugin.getConfig().getString("maps."+mode+".source",fallback)).normalize().toRealPath();
        if(!path.startsWith(root))throw new IOException("map source outside plugin directory");
        return path;
    }
    record Plan(Colosseum.Slot slot,Kind kind,Path directory,Path source,String cacheKey) {}
    Plan plan(Colosseum.Slot slot)throws Exception{
        String name="colosseum_"+slot.name();
        if(!name.matches("colosseum_[a-z0-9_-]+"))throw new IOException("unsafe world name");
        Path dir=dimensionDirectory(Bukkit.getServer().getLevelDirectory(),name);
        Kind kind=kind(slot.mode());
        Path src=kind==Kind.SUPERFLAT?null:source(slot.mode(),kind==Kind.SCHEMATIC?"sumo.schem":"templates/"+slot.mode());
        var section=plugin.getConfig().getConfigurationSection("maps."+slot.mode());
        String config="template-format-v3-worldedit-7.4.5-dimension|"+Bukkit.getMinecraftVersion()+"|"+(section==null?"":new TreeMap<>(section.getValues(true)));
        return new Plan(slot,kind,dir,src,config);
    }
    static Path dimensionDirectory(Path level,String name)throws IOException{
        if(!name.matches("colosseum_[a-z0-9_-]+"))throw new IOException("unsafe dimension name");
        Path root=level.toRealPath();
        // A newly provisioned server has no custom dimensions yet. Prepare only
        // these two known parents, refusing symlinks at either step so the arena
        // filesystem lane can never escape the server's verified level root.
        Path dimensions=root.resolve("dimensions");
        Path parent=dimensions.resolve("minecraft");
        for(Path directory:List.of(dimensions,parent)){
            if(!Files.exists(directory,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(directory);
            if(Files.isSymbolicLink(directory)||!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)
                ||!directory.toRealPath().equals(directory))throw new IOException("unsafe dimension root");
        }
        return parent.resolve(name);
    }
    static String key(Plan plan)throws Exception{
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        digest.update(plan.cacheKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try(var in=Files.newInputStream(plan.source())){byte[] buf=new byte[65536];int n;while((n=in.read(buf))!=-1)digest.update(buf,0,n);}
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
    static void initializeDirectory(Path dir)throws IOException{
        if(Files.exists(dir,LinkOption.NOFOLLOW_LINKS))removeOwned(dir);
        Files.createDirectory(dir);
        Files.writeString(dir.resolve(".colosseum-owned"),dir.getFileName().toString(),StandardOpenOption.CREATE_NEW);
    }
    World load(Plan plan,boolean paste)throws Exception{
        var slot=plan.slot();String name=plan.directory().getFileName().toString();Kind kind=plan.kind();
        if(Bukkit.getWorld(name)!=null)throw new IllegalStateException("world already loaded");
        WorldCreator creator=new WorldCreator(name);
        if(kind==Kind.SUPERFLAT)creator.type(WorldType.FLAT).generateStructures(false);
        if(kind==Kind.SCHEMATIC)creator.generateStructures(false).generator(new org.bukkit.generator.ChunkGenerator(){
            @Override public boolean shouldGenerateNoise(){return false;}
            @Override public boolean shouldGenerateSurface(){return false;}
            @Override public boolean shouldGenerateCaves(){return false;}
            @Override public boolean shouldGenerateDecorations(){return false;}
            @Override public boolean shouldGenerateMobs(){return false;}
            @Override public boolean shouldGenerateStructures(){return false;}
        });
        World world=creator.createWorld();
        if(world==null)throw new IOException("world creation failed");
        try{
            if(!world.getWorldPath().toRealPath().equals(plan.directory().toRealPath()))throw new IOException("unexpected dimension storage path");
            world.setAutoSave(false);world.setDifficulty(Difficulty.NORMAL);
            world.getWorldBorder().setCenter(0,0);
            world.getWorldBorder().setSize(plugin.getConfig().getDouble("maps."+slot.mode()+".border",slot.mode().equals("sumo")?140:64));
            world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION,!slot.mode().equals("uhc"));
            world.setGameRule(GameRules.SPAWN_MOBS,false);
            world.setGameRule(GameRules.ADVANCE_TIME,false);
            world.setTime(6000);
            if(paste)Schematic.paste(plan.source(),world);
            for(int side=0;side<2;side++){
                Location spawn=spawn(slot.mode(),world,side);
                if(!spawn.clone().subtract(0,1,0).getBlock().getType().isSolid()||!spawn.getBlock().isPassable()||!spawn.clone().add(0,1,0).getBlock().isPassable())throw new IOException("unsafe spawn");
            }
            return world;
        }catch(Exception e){Bukkit.unloadWorld(world,false);throw e;}
    }
    Location spawn(String mode,World world,int side){
        String key="maps."+mode+".spawn-"+(side+1)+".";
        double x=plugin.getConfig().getDouble(key+"x",side==0?-3.5:4.5),z=plugin.getConfig().getDouble(key+"z",.5);
        double y=plugin.getConfig().getDouble(key+"y",kind(mode)==Kind.SCHEMATIC?81:world.getHighestBlockYAt((int)Math.floor(x),(int)Math.floor(z))+1);
        return new Location(world,x,y,z,(float)plugin.getConfig().getDouble(key+"yaw",side==0?-90:90),0);
    }
    static void copyTemplate(Path source,Path target)throws IOException{
        if(Files.isSymbolicLink(source)||!Files.isDirectory(source)||!Files.isDirectory(source.resolve("region")))throw new IOException("template missing dimension region");
        requireOwned(target);
        try(var files=Files.walk(source)){
            for(Path path:files.toList()){
                if(Files.isSymbolicLink(path))throw new IOException("template symlink");
                Path relative=source.relativize(path);
                if(relative.getNameCount()==0||relative.toString().isEmpty())continue;
                String first=relative.getName(0).toString();
                if(!Set.of("region","entities","poi").contains(first))continue;
                Path dest=target.resolve(relative);
                if(Files.isDirectory(path))Files.createDirectories(dest);else Files.copy(path,dest);
            }
        }
    }
    static void requireOwned(Path dir)throws IOException{
        if(Files.isSymbolicLink(dir)||!Files.isRegularFile(dir.resolve(".colosseum-owned"),LinkOption.NOFOLLOW_LINKS)||!Files.readString(dir.resolve(".colosseum-owned")).equals(dir.getFileName().toString()))throw new IOException("unowned world directory");
    }
    static void removeOwned(Path dir)throws IOException{
        requireOwned(dir);
        try(var files=Files.walk(dir)){for(Path f:files.sorted(Comparator.reverseOrder()).toList())Files.delete(f);}
    }
    Path unload(Colosseum.Slot slot)throws Exception{
        Path dir=slot.world().getWorldPath().toRealPath();
        if(!dir.equals(dimensionDirectory(Bukkit.getServer().getLevelDirectory(),"colosseum_"+slot.name())))throw new IOException("unsafe world path");
        requireOwned(dir);
        if(!Bukkit.unloadWorld(slot.world(),false))throw new IOException("world in use");
        return dir;
    }
}
