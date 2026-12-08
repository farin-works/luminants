package org.luminants.colosseum;

import com.google.gson.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Small write-ahead journal. A batch is persisted before any callback is sent. */
final class PendingEvents {
    static final int MAX_BATCHES=256, MAX_BYTES=2*1024*1024;
    record Event(String path, JsonObject body) {
        Event {
            if(!path.matches("matches/[0-9a-f-]{36}/(events|finish|disconnect|player-connected|server-failure|start)"))
                throw new IllegalArgumentException("invalid callback path");
            UUID.fromString(path.split("/")[1]);
            boolean empty=path.endsWith("/server-failure")||path.endsWith("/start");
            if(empty != (body==null))throw new IllegalArgumentException("invalid body");
            if(body!=null)UUID.fromString(body.get("eventId").getAsString());
        }
        static Event of(String path,Map<String,?> body){return new Event(path,body==null?null:new Gson().toJsonTree(body).getAsJsonObject());}
    }
    record Batch(UUID id,List<Event> events) {
        Batch {if(id==null||events==null||events.isEmpty()||events.size()>2)throw new IllegalArgumentException("invalid batch");events=List.copyOf(events);}
    }
    private final Path file;
    private final Gson gson=new Gson();
    private List<Batch> pending; private boolean poisoned;
    PendingEvents(Path file)throws IOException{
        this.file=file;
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
            if(Files.isSymbolicLink(file)||!Files.isRegularFile(file)||Files.size(file)>MAX_BYTES||!Files.getPosixFilePermissions(file).equals(PosixFilePermissions.fromString("rw-------")))throw new IOException("invalid journal");
            try{
                Batch[] entries=gson.fromJson(Files.readString(file),Batch[].class);
                if(entries==null||entries.length>MAX_BATCHES)throw new IOException("invalid journal size");
                pending=new ArrayList<>(List.of(entries));
                if(pending.stream().map(Batch::id).distinct().count()!=pending.size())throw new IOException("duplicate batch");
            }catch(RuntimeException e){throw new IOException("invalid journal",e);}
        }else pending=new ArrayList<>();
    }
    synchronized List<Batch> snapshot(){return List.copyOf(pending);}
    synchronized Batch append(List<Event> events)throws IOException{
        if(poisoned||pending.size()>=MAX_BATCHES)throw new IOException("journal full");
        Batch batch=new Batch(UUID.randomUUID(),events);
        var next=new ArrayList<>(pending);next.add(batch);store(next);return batch;
    }
    synchronized void advance(UUID id)throws IOException{
        var next=new ArrayList<>(pending);
        for(int i=0;i<next.size();i++)if(next.get(i).id().equals(id)){
            var b=next.get(i);if(b.events().size()==1)next.remove(i);else next.set(i,new Batch(id,b.events().subList(1,b.events().size())));
            store(next);return;
        }
    }
    synchronized void discard(UUID id)throws IOException{
        var next=new ArrayList<>(pending);next.removeIf(b->b.id().equals(id));store(next);
    }
    private void store(List<Batch> next)throws IOException{
        if(poisoned)throw new IOException("journal poisoned");
        byte[] bytes=gson.toJson(next).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(bytes.length>MAX_BYTES)throw new IOException("journal bytes exceeded");
        Path parent=file.toAbsolutePath().getParent();
        Path tmp=Files.createTempFile(parent,"pending-events-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try{
            try(var channel=FileChannel.open(tmp,StandardOpenOption.WRITE)){var buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            pending=next;
            try(var dir=FileChannel.open(parent,StandardOpenOption.READ)){dir.force(true);}
            catch(IOException e){poisoned=true;throw e;}
        }finally{Files.deleteIfExists(tmp);}
    }
}
