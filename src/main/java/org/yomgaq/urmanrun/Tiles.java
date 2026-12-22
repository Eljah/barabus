package org.yomgaq.urmanrun;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.awt.*;
import java.awt.image.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import static org.yomgaq.urmanrun.Barabus.*;

/** Pre-render transparent static XYZ PNGs in compact indexed packs. No runtime routing or server. */
final class Tiles {
 static final int SIZE=256,PACK=450_000,TILE_PACK=1_800_000,MIN_Z=8;
 record Mark(double x,double y,double x2,double y2,int argb,float width,boolean dot,int priority){}
 record Key(int x,int y){}
 static double wx(double lon,int z){return (lon+180)/360*(1L<<z)*SIZE;}
 static double wy(double lat,int z){double rad=Math.toRadians(lat);return (1-Math.log(Math.tan(rad)+1/Math.cos(rad))/Math.PI)/2*(1L<<z)*SIZE;}
 static int stopColor(int id){float hue=(float)((id*.618033988749895)%1);return 0xdc000000|(Color.HSBtoRGB(hue,.72f,.80f)&0xffffff);}
 static int bandColor(int band){return 0xe6000000|((band+1)*16<<16);}
 static int noAccess(){return 0xe6f00000;}
 static float width(double demand){return (float)Math.max(1.0,Math.min(7,1+Math.log1p(demand)/2.1));}
 static Mark line(double x,double y,double a,double b,int color,double weight,int priority){return new Mark(x,y,a,b,color,width(weight),false,priority);}
 static Mark dot(double x,double y,int color,double weight,int priority){return new Mark(x,y,x,y,color,(float)Math.max(2,Math.min(9,2+Math.log1p(weight))),true,priority);}
 static void split(List<Mark> out,double x,double y,double a,double b,double d1,double d2,double w){
   if(d1<d2){double tmp=x;x=a;a=tmp;tmp=y;y=b;b=tmp;tmp=d1;d1=d2;d2=tmp;}
   ArrayList<Double> f=new ArrayList<>();f.add(0.);if(d1>d2)for(int limit:LIMITS)if(limit<d1&&limit>d2)f.add((d1-limit)/(d1-d2));f.add(1.);Collections.sort(f);
   for(int i=1;i<f.size();i++){double lo=f.get(i-1),hi=f.get(i),mid=(lo+hi)/2;int band=bucket(d1+(d2-d1)*mid);
     out.add(line(x+(a-x)*lo,y+(b-y)*lo,x+(a-x)*hi,y+(b-y)*hi,bandColor(band),w,band));}
 }
 static void gzip(JsonNode node,Path p)throws Exception{Files.createDirectories(p.getParent());try(var out=new GZIPOutputStream(Files.newOutputStream(p))){J.writeValue(out,node);}ArrayNode parts=J.createArrayNode();if(Files.size(p)<=PACK){parts.add(p.getFileName().toString());}else{try(InputStream in=Files.newInputStream(p)){int i=0;byte[] part;while((part=in.readNBytes(PACK)).length>0){String name=p.getFileName()+String.format(".part-%03d",i++);Files.write(p.resolveSibling(name),part);parts.add(name);}}Files.delete(p);}J.writeValue(p.resolveSibling(p.getFileName().toString().replace(".json.gz",".parts.json")).toFile(),parts);}
 static void render(String layer,List<Mark> marks,Path dest,int max)throws Exception{
   marks.sort(Comparator.comparingInt(Mark::priority).thenComparingDouble(Mark::width));
   Path folder=dest.resolve("tiles").resolve(layer);Files.createDirectories(folder);ObjectNode index=J.createObjectNode();index.put("minZoom",MIN_Z).put("maxZoom",max);ObjectNode zooms=index.putObject("zooms");long tiles=0,bytes=0;
   for(int z=MIN_Z;z<=max;z++){
     Map<Key,List<Mark>> cells=new TreeMap<>(Comparator.comparingInt(Key::x).thenComparingInt(Key::y));
     for(Mark m:marks){double x=wx(m.x,z),y=wy(m.y,z),x2=wx(m.x2,z),y2=wy(m.y2,z),pad=m.width+1;
       int xlo=(int)Math.floor((Math.min(x,x2)-pad)/SIZE),xhi=(int)Math.floor((Math.max(x,x2)+pad)/SIZE),ylo=(int)Math.floor((Math.min(y,y2)-pad)/SIZE),yhi=(int)Math.floor((Math.max(y,y2)+pad)/SIZE);
       for(int i=xlo;i<=xhi;i++)for(int j=ylo;j<=yhi;j++)cells.computeIfAbsent(new Key(i,j),k->new ArrayList<>()).add(m);
     }
     ObjectNode entries=zooms.putObject(""+z);int packNo=0;ByteArrayOutputStream pack=new ByteArrayOutputStream();
     for(var cell:cells.entrySet()){
       Key k=cell.getKey();BufferedImage im=new BufferedImage(SIZE,SIZE,BufferedImage.TYPE_INT_ARGB);Graphics2D g=im.createGraphics();
       // Exact encoded band colours; antialiasing would destroy the code at edges.
       g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_OFF);g.setComposite(AlphaComposite.Src);
       for(Mark m:cell.getValue()){
         int x=(int)Math.round(wx(m.x,z)-k.x*SIZE),y=(int)Math.round(wy(m.y,z)-k.y*SIZE),x2=(int)Math.round(wx(m.x2,z)-k.x*SIZE),y2=(int)Math.round(wy(m.y2,z)-k.y*SIZE);
         g.setColor(new Color(m.argb,true));float stroke=(float)Math.max(.8,m.width*(z<13?.6:1));
         if(m.dot){if(z>=13||m.priority>=99){int d=(int)Math.ceil(stroke);g.fillOval(x-d/2,y-d/2,d,d);}}
         else{g.setStroke(new BasicStroke(stroke,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));g.drawLine(x,y,x2,y2);}
       }g.dispose();
       ByteArrayOutputStream png=new ByteArrayOutputStream();ImageIO.write(im,"png",png);byte[] b=png.toByteArray();
       if(pack.size()+b.length>TILE_PACK&&pack.size()>0){Files.write(folder.resolve(z+"-"+packNo+".bin"),pack.toByteArray());bytes+=pack.size();packNo++;pack.reset();}
       entries.set(k.x+"/"+k.y,arr(packNo,pack.size(),b.length));pack.write(b);tiles++;
     }
     if(pack.size()>0){Files.write(folder.resolve(z+"-"+packNo+".bin"),pack.toByteArray());bytes+=pack.size();}
   }
   index.put("tileCount",tiles).put("bytes",bytes);J.writeValue(folder.resolve("index.json").toFile(),index);System.out.printf(Locale.ROOT,"Tiles %s: %d PNGs, %.2f MB%n",layer,tiles,bytes/1e6);
 }
 static ObjectNode profile(Path source,Path dest,String p,int max)throws Exception{
   JsonNode data=J.readTree(source.resolve(p+".json").toFile());List<Mark> catchment=new ArrayList<>(),norm=new ArrayList<>();
   for(JsonNode e:data.path("edges")){
     double x=e.get(0).asDouble(),y=e.get(1).asDouble(),a=e.get(2).asDouble(),b=e.get(3).asDouble(),d1=e.get(5).asDouble(),d2=e.get(6).asDouble(),w=e.get(7).asDouble();int root=e.get(4).asInt();
     catchment.add(line(x,y,a,b,stopColor(root),w,(int)Math.min(10000,w)));split(norm,x,y,a,b,d1,d2,w);
   }
   for(JsonNode h:data.path("homes")){
     double x=h.get(3).asDouble(),y=h.get(4).asDouble(),w=h.get(5).asDouble(),d=h.get(8).asDouble();int root=h.get(7).asInt();int band=d<0?14:bucket(d);
     catchment.add(dot(x,y,root<0?0xff777777:stopColor(root),w,90));norm.add(dot(x,y,d<0?noAccess():bandColor(band),w,90+band));
   }
   for(JsonNode s:data.path("stops")){
     double x=s.get(2).asDouble(),y=s.get(3).asDouble(),w=s.get(5).asDouble();catchment.add(dot(x,y,0xff152a38,w,99));norm.add(dot(x,y,0xff00c000,w,99));
   }
   render(p+"-catchment",catchment,dest,max);render(p+"-distance",norm,dest,max);
   ObjectNode details=J.createObjectNode();details.set("homes",data.path("homes"));details.set("stops",data.path("stops"));gzip(details,dest.resolve("details").resolve(p+".json.gz"));return (ObjectNode)data.path("summary");
 }
 static ObjectNode intervals(Path source,Path dest,String kind,int max)throws Exception{
   JsonNode data=J.readTree(source.resolve(kind+"-intervals.json").toFile());List<Mark> marks=new ArrayList<>();
   for(JsonNode e:data.path("pieces")){
     double d=e.get(5).asDouble();int band=bucket(d); // G channel encodes tram vs bus for mode-specific SP thresholds.
     int c=bandColor(band)|(e.get(9).asText().equals("3")?0x00008000:0);marks.add(line(e.get(0).asDouble(),e.get(1).asDouble(),e.get(2).asDouble(),e.get(3).asDouble(),c,20,band));
   }
   render("interval-"+kind,marks,dest,max);gzip(data,dest.resolve("details").resolve(kind+"-intervals.json.gz"));
   ObjectNode summary=J.createObjectNode().put("intervals",data.path("intervalCount").asInt()).put("unmatchedStopPairs",data.path("unmatchedStopPairs").asInt()).put("raceCount",data.path("raceCount").asInt());
   ArrayNode limits=summary.putArray("limits");for(int limit:LIMITS){int n=0;double length=0;for(JsonNode e:data.path("intervals"))if(e.path("length").asDouble()>limit){n++;length+=e.path("matchedLength").asDouble();}limits.addObject().put("m",limit).put("exceeding",n).put("matchedRouteMetres",round(length));}
   return summary;
 }
 static void run(Path source,Path dest,int max)throws Exception{
   Files.createDirectories(dest);ImageIO.setUseCache(false);ObjectNode manifest=J.createObjectNode();manifest.put("model","barabus-v1").put("tileEncoding","PNG in static byte packs").put("minZoom",MIN_Z).put("maxNativeZoom",max);manifest.set("thresholds",J.valueToTree(LIMITS));manifest.set("bounds",arr(ArchiveBox.S,ArchiveBox.W,ArchiveBox.N,ArchiveBox.E));
   ObjectNode profiles=manifest.putObject("profiles"),intervals=manifest.putObject("intervals");
   for(String p:PROFILE)profiles.set(p,profile(source,dest,p,max));for(String p:List.of("corridor","route"))intervals.set(p,intervals(source,dest,p,max));
   if(Files.exists(source.resolve("provenance.json")))manifest.setAll((ObjectNode)J.readTree(source.resolve("provenance.json").toFile()));J.writeValue(dest.resolve("manifest.json").toFile(),manifest);
 }
}
