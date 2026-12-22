package org.yomgaq.urmanrun;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.yomgaq.urmanrun.Barabus.*;
/** Deterministic static delivery packing, without recalculating raster content. */
final class Repack {
 static final int SIZE=1800000;
 public static void main(String[] args)throws Exception{
   Path src=Path.of(args[0]),dest=Path.of(args[1]);Files.createDirectories(dest);
   ObjectNode idx=(ObjectNode)J.readTree(src.resolve("index.json").toFile());
   for(var zoom:idx.withObject("zooms").properties()){
     String z=zoom.getKey();ObjectNode entries=(ObjectNode)zoom.getValue();int oldNo=-1,newNo=0;
     byte[] old=null;ByteArrayOutputStream out=new ByteArrayOutputStream();
     for(var item:entries.properties()){
       JsonNode e=item.getValue();int n=e.get(0).asInt(),off=e.get(1).asInt(),len=e.get(2).asInt();
       if(n!=oldNo){old=Files.readAllBytes(src.resolve(z+"-"+n+".bin"));oldNo=n;}
       if(out.size()+len>SIZE&&out.size()>0){Files.write(dest.resolve(z+"-"+newNo++ +".bin"),out.toByteArray());out.reset();}
       entries.set(item.getKey(),arr(newNo,out.size(),len));out.write(old,off,len);
     }
     if(out.size()>0)Files.write(dest.resolve(z+"-"+newNo+".bin"),out.toByteArray());
   }
   J.writeValue(dest.resolve("index.json").toFile(),idx);
 }
}
