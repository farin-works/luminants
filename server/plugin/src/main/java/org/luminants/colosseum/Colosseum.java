package org.luminants.colosseum;

import com.google.gson.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.block.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class Colosseum extends JavaPlugin  {
    static final String CHANNEL="luminants:match";
    final Map<String,Slot> slots=new HashMap<>();
    final MatchEngine engine=new MatchEngine(this);
    final ArenaManager arenas=new ArenaManager(this);
    final ExecutorService io=Executors.newSingleThreadExecutor();
    Backend api;
    boolean busy, initialized; volatile boolean stopping;
    record Slot(String name,String mode,UUID id,World world) {}
    @Override public void onEnable(){
        saveDefaultConfig();
        api=new Backend(getConfig().getString("backend"),null);
        getServer().getPluginManager().registerEvents(engine,this);
        getServer().getMessenger().registerIncomingPluginChannel(this,CHANNEL,engine::message);
        getServer().getMessenger().registerOutgoingPluginChannel(this,CHANNEL);
        getServer().getScheduler().runTaskTimer(this,this::poll,1,40);
        getServer().getScheduler().runTaskTimer(this,engine::tick,1,10);
    }
    void main(Runnable r){if(!stopping)getServer().getScheduler().runTask(this,r);}
    interface Call {void run() throws Exception;}
    void submit(Call call,Runnable failure){io.submit(()->{try{call.run();}catch(Exception e){getLogger().warning(e.getClass().getSimpleName()+": backend operation failed");main(failure);}});}
    void poll(){
        if(busy||stopping)return;busy=true;
        if(!initialized){
            var cfg=getConfig().getConfigurationSection("slots");
            Map<String,Integer> counts=new LinkedHashMap<>();
            for(String mode:cfg.getKeys(false)) {int n=cfg.getInt(mode);if(n>0&&n<=16)counts.put(mode,n);}
            String region=getConfig().getString("region"),address=getConfig().getString("address");
            boolean testSlots=getConfig().getBoolean("test-slots",false);
            submit(()->{
                Path cred=getDataFolder().toPath().resolve("credential");
                if(Files.exists(cred)){
                    if(Files.isSymbolicLink(cred)||!Files.isRegularFile(cred)||!Files.getPosixFilePermissions(cred).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))throw new IllegalStateException("unsafe credential file");
                    api.token=Files.readString(cred).strip();
                    // Fence stale allocations before preparing new local worlds.
                    try{api.post("servers/drain",null);}catch(Backend.Failure e){if(e.status!=401)throw e;}
                    var stale=api.get("servers/assignments").getAsJsonArray("items");
                    for(var item:stale){
                        UUID match=MatchEngine.uuid(item.getAsJsonObject(),"matchId");
                        try{api.post("matches/"+match+"/server-failure",null);}catch(Backend.Failure e){if(e.status!=409&&e.status!=404)throw e;}
                    }
                }
                else {
                    api.token=System.getenv("SERVER_API_KEY");
                    if(api.token==null||api.token.isBlank())throw new IllegalStateException("missing bootstrap");
                    var registered=api.post("servers/register",Map.of("region",region,"address",address,"supportedModes",counts.keySet(),"capacity",counts.values().stream().mapToInt(Integer::intValue).sum()+(testSlots?counts.size():0)));
                    api.token=registered.get("credential").getAsString();
                    Files.createFile(cred,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                    Files.writeString(cred,api.token);
                }
                var records=new ArrayList<Slot>();
                for(var entry:counts.entrySet())for(int i=0;i<entry.getValue();i++){
                    String name=entry.getKey()+"-"+i;
                    var registered=api.post("servers/arenas",Map.of("modeId",entry.getKey(),"name",name,"test",false));
                    UUID id=UUID.fromString(registered.get("arenaId").getAsString());
                    api.post("servers/arenas/"+id+"/readiness",Map.of("ready",false));
                    records.add(new Slot(name,entry.getKey(),id,null));
                    if(i==0&&testSlots){
                        String testName="test-"+name;
                        var test=api.post("servers/arenas",Map.of("modeId",entry.getKey(),"name",testName,"test",true));
                        UUID testId=MatchEngine.uuid(test,"arenaId");
                        api.post("servers/arenas/"+testId+"/readiness",Map.of("ready",false));
                        records.add(new Slot(testName,entry.getKey(),testId,null));
                    }
                }
                main(()->arenas.prepareAll(records,()->{
                    var ready=List.copyOf(slots.values());
                    submit(()->{for(var slot:ready)readiness(slot,true);api.post("servers/resume",null);main(()->{initialized=true;busy=false;});},()->busy=false);
                }));
            },()->busy=false);
        }else submit(()->{
            api.post("servers/heartbeat",null);
            var items=api.get("servers/assignments").getAsJsonArray("items");
            main(()->{try{engine.reconcile(items);}finally{busy=false;}});
        },()->busy=false);
    }
    void readiness(Slot slot,boolean ready)throws Exception{api.post("servers/arenas/"+slot.id+"/readiness",Map.of("ready",ready));}
    @Override public void onDisable(){stopping=true;arenas.shutdown();io.shutdownNow();try{io.awaitTermination(6,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}if(api!=null&&api.token!=null)try{api.post("servers/drain",null);}catch(Exception e){getLogger().warning("Drain failed; heartbeat expiry will take over");}}
}
