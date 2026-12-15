package org.luminants.colosseum;

import org.bukkit.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class ArenaManager {
    private final Colosseum plugin;
    final WorldProvider worlds;
    // Single bounded filesystem lane, separate from backend heartbeats.
    private final ThreadPoolExecutor disk=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(128));
    private final Map<String,Path> cache=new HashMap<>();
    ArenaManager(Colosseum plugin){this.plugin=plugin;worlds=new WorldProvider(plugin);}
    void disk(Colosseum.Call action,Runnable failure){
        try{disk.execute(()->{try{action.run();}catch(Exception e){plugin.getLogger().warning("Arena filesystem operation failed: "+e.getClass().getSimpleName()+": "+e.getMessage());plugin.main(failure);}});}
        catch(RejectedExecutionException e){failure.run();}
    }
    void prepareAll(List<Colosseum.Slot> records,Runnable done){
        var queue=new ArrayDeque<>(records);
        next(queue,done);
    }
    private void next(ArrayDeque<Colosseum.Slot> queue,Runnable done){
        var slot=queue.poll();
        if(slot==null){done.run();return;}
        if(plugin.slots.containsKey(slot.name())){next(queue,done);return;}
        prepare(slot,w->{plugin.slots.put(slot.name(),new Colosseum.Slot(slot.name(),slot.mode(),slot.id(),w));next(queue,done);},()->next(queue,done));
    }
    void prepare(Colosseum.Slot slot,Consumer<World> success,Runnable failure){
        try{
            var plan=worlds.plan(slot);
            if(Bukkit.getWorld(plan.directory().getFileName().toString())!=null)throw new IllegalStateException("world already loaded");
            if(plan.kind()!=WorldProvider.Kind.SCHEMATIC){copyAndLoad(plan,plan.source(),success,failure);return;}
            Path known=cache.get(slot.mode());
            if(known!=null){copyAndLoad(plan,known,success,failure);return;}
            disk(()->{
                String hash=WorldProvider.key(plan);
                Path template=plan.directory().getParent().resolve("colosseum_cache_"+hash);
                // A failed warmup can leave a loaded world. Never remove its files.
                plugin.main(()->{
                    if(Bukkit.getWorld(template.getFileName().toString())!=null){failure.run();return;}
                    prepareTemplate(plan,template,hash,success,failure);
                });
            },failure);
        }catch(Exception e){plugin.getLogger().warning("Arena preparation failed: "+slot.name());failure.run();}
    }
    private void prepareTemplate(WorldProvider.Plan plan,Path template,String hash,Consumer<World> success,Runnable failure){
        disk(()->{
                var slot=plan.slot();
                boolean complete=Files.isRegularFile(template.resolve(".colosseum-complete"),LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(template.resolve(".colosseum-complete")).equals(hash)
                    && Files.isDirectory(template.resolve("region"));
                if(complete){WorldProvider.requireOwned(template);plugin.main(()->{cache.put(slot.mode(),template);copyAndLoad(plan,template,success,failure);});return;}
                WorldProvider.initializeDirectory(template);
                plugin.main(()->{
                    try{
                        var warmup=new WorldProvider.Plan(slot,plan.kind(),template,plan.source(),plan.cacheKey());
                        World world=worlds.load(warmup,true);
                        world.save();
                        if(!Bukkit.unloadWorld(world,true))throw new IllegalStateException("template unload failed");
                        disk(()->{
                            Files.writeString(template.resolve(".colosseum-complete"),hash,StandardOpenOption.CREATE_NEW);
                            plugin.main(()->{cache.put(slot.mode(),template);copyAndLoad(plan,template,success,failure);});
                        },failure);
                    }catch(Exception e){plugin.getLogger().warning("Schematic warmup failed: "+slot.name());failure.run();}
                });
        },failure);
    }
    private void copyAndLoad(WorldProvider.Plan plan,Path source,Consumer<World> success,Runnable failure){
        disk(()->{
            WorldProvider.initializeDirectory(plan.directory());
            if(source!=null)WorldProvider.copyTemplate(source,plan.directory());
            plugin.main(()->{
                try{success.accept(worlds.load(plan,false));}
                catch(Exception e){plugin.getLogger().warning("Arena world load failed: "+plan.slot().name());failure.run();}
            });
        },failure);
    }
    void cleanup(MatchEngine.Match m){
        m.active=false;m.terminal=true;plugin.engine.removeBot(m);plugin.engine.matches.remove(m.id);
        for(var p:m.players)if(p!=null&&p.isOnline())p.kick(net.kyori.adventure.text.Component.text("Match complete"));
        var old=m.slot;plugin.slots.remove(old.name());
        plugin.getServer().getScheduler().runTask(plugin,()->{
            try{
                worlds.unload(old);
                prepare(old,w->{
                    var fresh=new Colosseum.Slot(old.name(),old.mode(),old.id(),w);
                    plugin.slots.put(fresh.name(),fresh);
                    plugin.submit(()->plugin.readiness(fresh,true),()->plugin.slots.remove(fresh.name()));
                },()->plugin.getLogger().warning("Slot remains disabled: "+old.name()));
            }catch(Exception e){plugin.getLogger().warning("Cleanup failed; slot remains disabled: "+old.name());}
        });
    }
    void shutdown(){disk.shutdownNow();}
}
