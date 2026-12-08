package org.luminants.colosseum;
import java.nio.file.*;
public class PolicyTest {
    public static void main(String[] args)throws Exception {
        Series s = new Series(5);
        check(!s.round(0)); check(!s.round(1)); check(!s.round(0)); check(s.round(0)); check(s.score(0)==3);
        try { s.round(1); throw new AssertionError(); } catch (IllegalStateException expected) { }
        Series b = new Series(1); for(int i=0;i<99;i++) check(!b.hit(0)); check(b.hit(0)); check(b.round(0)); check(!b.hit(0));
        Path root=Files.createTempDirectory("colosseum-policy");
        try{
            Path src=root.resolve("source"),dest=root.resolve("arena");
            Files.createDirectory(src);Files.writeString(src.resolve("level.dat"),"map");Files.writeString(src.resolve("uid.dat"),"identity");
            WorldProvider.initializeDirectory(dest);
            WorldProvider.copyTemplate(src,dest);
            check(Files.readString(dest.resolve("level.dat")).equals("map"));check(!Files.exists(dest.resolve("uid.dat")));
            try{WorldProvider.removeOwned(src);throw new AssertionError();}catch(java.io.IOException expected){}
            check(Files.exists(src.resolve("level.dat")));
            WorldProvider.removeOwned(dest);check(!Files.exists(dest));
        }finally{try(var paths=Files.walk(root)){for(var path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.delete(path);}}
    }
    static void check(boolean condition) { if (!condition) throw new AssertionError(); }
}
