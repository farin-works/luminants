package org.luminants.colosseum;

import com.google.gson.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.util.*;

/** Raw UTF-8 plugin messages; no Minecraft string or array length prefix. */
final class MatchWire {
    static final int MAX_BYTES=8192;
    private static final Gson GSON=new Gson();
    record Permit(UUID matchId,UUID playerId,String token){
        @Override public String toString(){return "Permit[REDACTED]";}
    }
    static Permit decodePermit(byte[] bytes){
        if(bytes.length==0||bytes.length>MAX_BYTES)return null;
        try{
            String json=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonObject obj=JsonParser.parseString(json).getAsJsonObject();
            JsonPrimitive version=obj.getAsJsonPrimitive("v");
            if(version==null||!version.isNumber()||version.getAsBigDecimal().intValueExact()!=1||!"permit".equals(string(obj,"type")))return null;
            String token=string(obj,"token");
            if(!token.matches("[A-Za-z0-9_-]{43}"))return null;
            return new Permit(uuid(obj,"matchId"),uuid(obj,"playerId"),token);
        }catch(RuntimeException|CharacterCodingException malformed){return null;}
    }
    private static String string(JsonObject obj,String key){
        JsonPrimitive value=obj.getAsJsonPrimitive(key);
        if(value==null||!value.isString())throw new IllegalArgumentException("invalid field");
        return value.getAsString();
    }
    private static UUID uuid(JsonObject obj,String key){
        String value=string(obj,key);UUID id=UUID.fromString(value);
        if(!id.toString().equalsIgnoreCase(value))throw new IllegalArgumentException("invalid UUID");
        return id;
    }
    static byte[] event(UUID matchId,long seq,UUID a,UUID b,String type,Map<String,?> data){
        var j=new JsonObject();
        j.addProperty("v",1);j.addProperty("type",type);j.addProperty("matchId",matchId.toString());
        j.addProperty("seq",seq);j.addProperty("playerAId",a.toString());j.addProperty("playerBId",b.toString());
        data.forEach((k,v)->{if(j.has(k))throw new IllegalArgumentException("reserved event field");j.add(k,GSON.toJsonTree(v));});
        byte[] bytes=j.toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length>MAX_BYTES)throw new IllegalArgumentException("event exceeds limit");
        return bytes;
    }
}
