package org.luminants.colosseum;

import org.bukkit.entity.Player;

/** Fail-closed check for the pinned Purpur 26.2 direct encrypted transport. */
final class ConnectionSecurity {
    private ConnectionSecurity(){}
    private static final java.util.concurrent.atomic.AtomicBoolean warned=new java.util.concurrent.atomic.AtomicBoolean();
    static boolean verified(Player player){
        if(!player.getServer().getOnlineMode()||!player.isOnline()||!player.getConnection().isConnected())return false;
        try{
            Object handle=player.getClass().getMethod("getHandle").invoke(player);
            Object listener=handle.getClass().getField("connection").get(handle);
            Object connection=listener.getClass().getField("connection").get(listener);
            var encrypted=connection.getClass().getDeclaredField("encrypted");
            if(!encrypted.trySetAccessible()||!encrypted.getBoolean(connection))return false;
            var channel=connection.getClass().getField("channel").get(connection);
            if(!(channel instanceof io.netty.channel.Channel netty)||!netty.isActive())return false;
            return netty.pipeline().get("decrypt")!=null&&netty.pipeline().get("encrypt")!=null;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){if(warned.compareAndSet(false,true))player.getServer().getLogger().warning("Luminants Arena: cannot verify pinned encrypted connection ("+e.getClass().getSimpleName()+"); admission denied");return false;}
    }
}
