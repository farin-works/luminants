package org.luminants.colosseum;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormats;
import com.sk89q.worldedit.function.operation.Operations;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.session.ClipboardHolder;
import org.bukkit.World;
import java.io.IOException;
import java.nio.file.*;

final class Schematic {
    static void paste(Path path,World world)throws Exception{
        var format=ClipboardFormats.findByPath(path);
        if(format==null)throw new IOException("unsupported schematic");
        try(var reader=format.getReader(Files.newInputStream(path))){
            var clipboard=reader.read();
            var size=clipboard.getDimensions();
            if((long)size.x()*size.y()*size.z()>3_000_000L)throw new IOException("schematic too large");
            // xSisyX Sumo Area: verified raw platform layer y22, centered floor y80.
            // Normalise origin to min corner so offsets cannot shift validated spawns.
            clipboard.setOrigin(clipboard.getMinimumPoint());
            try(var edit=WorldEdit.getInstance().newEditSessionBuilder().world(BukkitAdapter.adapt(world)).maxBlocks(3_000_000).build()){
                edit.setFastMode(true);
                edit.setSideEffectApplier(com.sk89q.worldedit.util.SideEffectSet.none().with(com.sk89q.worldedit.util.SideEffect.LIGHTING,com.sk89q.worldedit.util.SideEffect.State.ON));
                Operations.complete(new ClipboardHolder(clipboard).createPaste(edit)
                    .to(BlockVector3.at(-size.x()/2,58,-size.z()/2))
                    .ignoreAirBlocks(true).copyEntities(false).copyBiomes(false).build());
            }
        }
    }
}
