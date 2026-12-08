package org.luminants.colosseum;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** Durable writes on a bounded single writer, delivery on the backend executor. */
final class CallbackDelivery {
    private final Colosseum plugin;
    private final PendingEvents journal;
    private record Receipt(Runnable success,Runnable failure){}
    private record Retry(int attempts,long due){}
    private final Map<UUID,Receipt> receipts=new ConcurrentHashMap<>();
    private final Map<UUID,Retry> retries=new HashMap<>();
    private final ThreadPoolExecutor writer=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(256));
    CallbackDelivery(Colosseum plugin,PendingEvents journal){this.plugin=plugin;this.journal=journal;}
    boolean empty(){return journal.snapshot().isEmpty();}
    void enqueue(List<PendingEvents.Event> events,Runnable success,Runnable failure){
        try{
            writer.execute(()->{
                try{
                    synchronized(journal){var batch=journal.append(events);receipts.put(batch.id(),new Receipt(success,failure));}
                }catch(IOException|RuntimeException e){persistenceFailure(failure);}
            });
        }catch(RejectedExecutionException e){persistenceFailure(failure);}
    }
    private void persistenceFailure(Runnable failure){
        plugin.getLogger().severe("Cannot persist match callback; stopping admission");
        plugin.persistenceFailed=true;
        plugin.main(failure);
    }
    void shutdown(){
        writer.shutdown();
        try{
            if(!writer.awaitTermination(15,TimeUnit.SECONDS)){
                plugin.getLogger().severe("Pending journal writes not fully flushed before shutdown");
                writer.shutdownNow();
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();writer.shutdownNow();}
    }
    boolean drain(boolean startup)throws Exception{
        long now=System.nanoTime();
        Set<String> blocked=new HashSet<>();
        int attempted=0;
        for(var batch:journal.snapshot()){
            String match=batch.events().getFirst().path().split("/")[1];
            if(!blocked.add(match))continue;
            if(attempted>=2)break;
            var retry=retries.get(batch.id());
            if(retry!=null&&retry.due()>now)continue;
            attempted++;
            try{
                for(var event:batch.events()){
                    plugin.api.postEvent(event);
                    try{journal.advance(batch.id());}catch(IOException e){plugin.persistenceFailed=true;plugin.getLogger().severe("Pending event acknowledgement could not be persisted");throw e;}
                }
                complete(batch.id(),true);
            }catch(Backend.Failure e){
                // Explicit stale/conflicting callback: no fabricated success.
                if(e.status==400||e.status==404||e.status==409){
                    plugin.getLogger().warning("Backend rejected persisted match callback (HTTP "+e.status+")");
                    try{journal.discard(batch.id());}catch(IOException failure){plugin.persistenceFailed=true;throw failure;}complete(batch.id(),false);
                }else if(e.status==401||e.status==403){
                    if(!startup)plugin.persistenceFailed=true;
                    // May represent stale heartbeat or revoked server; retain evidence and fail closed.
                    defer(batch.id(),System.nanoTime());
                    if(startup)throw e;
                }else defer(batch.id(),System.nanoTime());
            }catch(IOException e){defer(batch.id(),System.nanoTime());}
        }
        return journal.snapshot().isEmpty();
    }
    private void complete(UUID id,boolean ok){
        retries.remove(id);
        var receipt=receipts.remove(id);
        if(receipt!=null)plugin.main(ok?receipt.success():receipt.failure());
    }
    static long backoffSeconds(int count){return Math.min(30,1L<<Math.min(5,Math.max(0,count-1)));}
    private void defer(UUID id,long now){
        int count=Math.min(10,retries.getOrDefault(id,new Retry(0,0)).attempts()+1);
        long seconds=backoffSeconds(count);
        retries.put(id,new Retry(count,now+seconds*1_000_000_000L));
    }
}
