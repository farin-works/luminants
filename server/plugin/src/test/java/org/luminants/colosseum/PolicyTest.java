package org.luminants.colosseum;
import java.nio.file.*;
public class PolicyTest {
    public static void main(String[] args)throws Exception {
        matchWire();
        check(Series.fallWinner(1)==1&&Series.fallWinner(2)==0&&Series.fallWinner(3)==-1);
        Series s = new Series(5);
        check(!s.round(0)); check(!s.round(1)); check(!s.round(0)); check(s.round(0)); check(s.score(0)==3);
        try { s.round(1); throw new AssertionError(); } catch (IllegalStateException expected) { }
        Series b = new Series(1); for(int i=0;i<99;i++) check(!b.hit(0)); check(b.hit(0)); check(b.round(0)); check(!b.hit(0));
        Path root=Files.createTempDirectory("colosseum-policy");
        try{
            Path src=root.resolve("source"),dest=root.resolve("arena");
            Files.createDirectory(src);Files.createDirectory(src.resolve("region"));Files.writeString(src.resolve("region/r.0.0.mca"),"map");Files.writeString(src.resolve("uid.dat"),"identity");
            WorldProvider.initializeDirectory(dest);
            WorldProvider.copyTemplate(src,dest);
            check(Files.readString(dest.resolve("region/r.0.0.mca")).equals("map"));check(!Files.exists(dest.resolve("uid.dat")));
            try{WorldProvider.removeOwned(src);throw new AssertionError();}catch(java.io.IOException expected){}
            check(Files.exists(src.resolve("region/r.0.0.mca")));
            WorldProvider.removeOwned(dest);check(!Files.exists(dest));
            Path level=root.resolve("level"),dimensions=level.resolve("dimensions/minecraft");
            Files.createDirectories(dimensions);
            Files.writeString(level.resolve("level.dat"),"shared metadata");
            Path overworld=dimensions.resolve("overworld");
            Files.createDirectory(overworld);Files.writeString(overworld.resolve("keep"),"user data");
            Path arena=WorldProvider.dimensionDirectory(level,"colosseum_test");
            WorldProvider.initializeDirectory(arena);
            WorldProvider.copyTemplate(src,arena);
            WorldProvider.initializeDirectory(arena);
            check(!Files.exists(arena.resolve("region")));
            check(Files.readString(level.resolve("level.dat")).equals("shared metadata"));
            check(Files.readString(overworld.resolve("keep")).equals("user data"));
            try{WorldProvider.dimensionDirectory(level,"../overworld");throw new AssertionError();}catch(java.io.IOException expected){}
            try{WorldProvider.removeOwned(overworld);throw new AssertionError();}catch(java.io.IOException expected){}
            WorldProvider.removeOwned(arena);
            callbackReplay(root);
        }finally{try(var paths=Files.walk(root)){for(var path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.delete(path);}}
    }
    static void matchWire(){
        var match=java.util.UUID.randomUUID();var a=java.util.UUID.randomUUID();var b=java.util.UUID.randomUUID();
        var token="x".repeat(43);
        var raw=new com.google.gson.JsonObject();raw.addProperty("v",1);raw.addProperty("type","permit");raw.addProperty("matchId",match.toString());raw.addProperty("playerId",a.toString());raw.addProperty("token",token);
        var utf8=java.nio.charset.StandardCharsets.UTF_8;
        var permit=MatchWire.decodePermit(raw.toString().getBytes(utf8));
        check(permit!=null&&permit.matchId().equals(match)&&permit.playerId().equals(a)&&permit.token().equals(token));
        check(!permit.toString().contains(token));
        raw.addProperty("v","1");check(MatchWire.decodePermit(raw.toString().getBytes(utf8))==null);
        raw.addProperty("v",1.5);check(MatchWire.decodePermit(raw.toString().getBytes(utf8))==null);
        raw.addProperty("v",1);raw.addProperty("token","bad");check(MatchWire.decodePermit(raw.toString().getBytes(utf8))==null);
        raw.addProperty("token",token);raw.addProperty("playerId","1-1-1-1-1");check(MatchWire.decodePermit(raw.toString().getBytes(utf8))==null);
        check(MatchWire.decodePermit(new byte[8193])==null);
        check(MatchWire.decodePermit(new byte[]{(byte)0xc3,0x28})==null);
        byte[] bytes=MatchWire.event(match,2,a,b,"round_finished",java.util.Map.of("winnerId",a,"scoreA",100,"scoreB",61));
        check(bytes[0]=='{'); // No UTF or VarInt framing.
        var event=com.google.gson.JsonParser.parseString(new String(bytes,utf8)).getAsJsonObject();
        check(event.get("v").getAsInt()==1&&event.get("seq").getAsLong()==2&&event.get("matchId").getAsString().equals(match.toString()));
        check(event.get("playerAId").getAsString().equals(a.toString())&&event.get("playerBId").getAsString().equals(b.toString()));
        check(event.get("winnerId").getAsString().equals(a.toString())&&event.get("scoreA").getAsInt()==100&&event.get("scoreB").getAsInt()==61);
        try{MatchWire.event(match,3,a,b,"state",java.util.Map.of("seq",0));throw new AssertionError();}catch(IllegalArgumentException expected){}
    }
    static void callbackReplay(Path root)throws Exception{
        var match=java.util.UUID.randomUUID();
        var eventId=java.util.UUID.randomUUID();
        var finishId=java.util.UUID.randomUUID();
        var winner=java.util.UUID.randomUUID();
        var event=PendingEvents.Event.of("matches/"+match+"/events",java.util.Map.of("eventId",eventId,"type","match.round_finished","data",java.util.Map.of("scoreA",100,"scoreB",61)));
        var finish=PendingEvents.Event.of("matches/"+match+"/finish",java.util.Map.of("eventId",finishId,"winnerId",winner,"reason","NORMAL"));
        Path file=root.resolve("pending-events.json");
        var journal=new PendingEvents(file);
        var batch=journal.append(java.util.List.of(event,finish));
        check(Files.getPosixFilePermissions(file).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        check(new PendingEvents(file).snapshot().getFirst().events().getFirst().body().equals(event.body()));
        var requests=new java.util.ArrayList<String>();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/",exchange->{
            var body=new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            int status;
            synchronized(requests){requests.add(body);status=requests.size()==1?503:200;}
            byte[] response="{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,response.length);
            try(var out=exchange.getResponseBody()){out.write(response);}
        });
        server.start();
        try{
            var backend=new Backend("http://127.0.0.1:"+server.getAddress().getPort(),"mock-only");
            try{backend.postEvent(event);throw new AssertionError();}catch(Backend.Failure expected){check(expected.status==503);}
            journal=new PendingEvents(file);
            var retry=journal.snapshot().getFirst();
            backend.postEvent(retry.events().getFirst());
            // Crash after backend acknowledgement, before durable journal advance.
            journal=new PendingEvents(file);backend.postEvent(journal.snapshot().getFirst().events().getFirst());
            synchronized(requests){check(requests.size()==3);check(requests.get(0).equals(requests.get(1)));check(requests.get(1).equals(requests.get(2)));}
            journal.advance(batch.id());
            journal=new PendingEvents(file);
            check(journal.snapshot().getFirst().events().size()==1);
            check(journal.snapshot().getFirst().events().getFirst().body().get("eventId").getAsString().equals(finishId.toString()));
            backend.postEvent(journal.snapshot().getFirst().events().getFirst());
            journal.advance(batch.id());
            check(new PendingEvents(file).snapshot().isEmpty());
        }finally{server.stop(0);}
        check(CallbackDelivery.backoffSeconds(1)==1&&CallbackDelivery.backoffSeconds(2)==2&&CallbackDelivery.backoffSeconds(100)==30);
        try{PendingEvents.Event.of("servers/drain",null);throw new AssertionError();}catch(IllegalArgumentException expected){}
        try{PendingEvents.Event.of("matches/"+match+"/finish",null);throw new AssertionError();}catch(IllegalArgumentException expected){}
        Path link=root.resolve("journal-link");
        Files.createSymbolicLink(link,file);
        try{new PendingEvents(link);throw new AssertionError();}catch(java.io.IOException expected){}
        Files.delete(link);
        Files.write(file,new byte[PendingEvents.MAX_BYTES+1]);
        try{new PendingEvents(file);throw new AssertionError();}catch(java.io.IOException expected){}
        Files.writeString(file,"malformed");
        try{new PendingEvents(file);throw new AssertionError();}catch(java.io.IOException expected){}
    }
    static void check(boolean condition) { if (!condition) throw new AssertionError(); }
}
