package org.yomgaq.analysis;

import java.util.*;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.index.strtree.STRtree;
import org.yomgaq.geo.*;
import org.yomgaq.osm.OsmData;

public final class Buildings {
    public final List<Place.Building> buildings=new ArrayList<>();
    public final List<Place.Entrance> entrances=new ArrayList<>();
    public final Map<String,Long> diagnostics=new TreeMap<>();
    public final List<Map<String,Object>> rejectedRelations=new ArrayList<>();
    public Buildings(OsmData data,Boundary city){
        Set<Long> relationOuters=new HashSet<>();
        Map<Long,List<Place.Building>> membership=new HashMap<>();
        List<OsmData.Relation> relations=new ArrayList<>(data.relations.values());relations.sort(Comparator.comparingLong(OsmData.Relation::id));
        for(OsmData.Relation r:relations)if(isBuilding(r.tags())){
            try{
                Geometry g=Boundary.build(data,r.id()).geometry();
                if(g.isEmpty()||!city.intersects(g))continue;
                Place.Building b=new Place.Building("relation:"+r.id(),g,Geo.project(g),r.tags());buildings.add(b);
                for(OsmData.Member m:r.members())if(m.type().equals("way")){OsmData.Way w=data.ways.get(m.ref());if(w!=null)for(long id:w.nodes())membership.computeIfAbsent(id,x->new ArrayList<>()).add(b);}
                for(OsmData.Member m:r.members())if(m.type().equals("way")&&(m.role().equals("outer")||m.role().isEmpty()))relationOuters.add(m.ref());
            }catch(RuntimeException ex){diagnostics.merge("BUILDING_RELATION_GEOMETRY_REJECTED",1L,Long::sum);rejectedRelations.add(Map.of("relationId",r.id(),"reason",ex.getMessage()==null?ex.getClass().getSimpleName():ex.getMessage()));}
        }
        List<OsmData.Way> ways=new ArrayList<>(data.ways.values());ways.sort(Comparator.comparingLong(OsmData.Way::id));
        for(OsmData.Way w:ways)if(isBuilding(w.tags())&&!relationOuters.contains(w.id())){
            Geometry g=Geo.polygon(data,w);
            if(g==null||g.isEmpty()){diagnostics.merge("INCOMPLETE_BUILDING_POLYGON",1L,Long::sum);continue;}
            if(!city.intersects(g))continue;
            Place.Building b=new Place.Building("way:"+w.id(),g,Geo.project(g),w.tags());buildings.add(b);for(long id:w.nodes())membership.computeIfAbsent(id,x->new ArrayList<>()).add(b);
        }
        STRtree index=new STRtree();for(Place.Building b:buildings)index.insert(b.metric.getEnvelopeInternal(),b);index.build();
        List<OsmData.Node> nodes=new ArrayList<>(data.nodes.values());nodes.sort(Comparator.comparingLong(OsmData.Node::id));
        for(OsmData.Node n:nodes){
            String entrance=n.tags().get("entrance");
            if(entrance==null&&n.tags().getOrDefault("building","").equals("entrance"))entrance="yes";
            if(entrance==null||entrance.equals("no")||!city.contains(n.lon(),n.lat()))continue;
            Place.Entrance e=new Place.Entrance(n);entrances.add(e);
            Point p=Geo.GF.createPoint(Geo.xy(n.lon(),n.lat()));Envelope env=new Envelope(p.getEnvelopeInternal());env.expandBy(.5);
            List<Place.Building> associated=membership.containsKey(n.id())?new ArrayList<>(new LinkedHashSet<>(membership.get(n.id()))):new ArrayList<>();
            if(!associated.isEmpty())e.buildingAssociation="OSM_NODE_MEMBERSHIP";
            else{
                Place.Building best=null;double distance=Double.POSITIVE_INFINITY;
                for(Object item:index.query(env)){Place.Building b=(Place.Building)item;double d=b.metric.getBoundary().distance(p);
                    if((d<=.5||b.metric.covers(p))&&(d<distance||(d==distance&&best!=null&&b.id.compareTo(best.id)<0))){best=b;distance=d;}}
                if(best!=null){associated.add(best);e.buildingAssociation="GEOMETRIC_INFERENCE";e.reasons.add("BUILDING_ASSOCIATION_INFERRED");}
            }
            for(Place.Building b:associated){b.entrances.add(e.id);e.buildingIds.add(b.id);if(e.address.isBlank())e.address=address(b.tags);}
            if(e.buildingIds.isEmpty())e.reasons.add("ENTRANCE_WITHOUT_BUILDING_ASSOCIATION");
            if(!address(n.tags()).isBlank())e.address=address(n.tags());
        }
        diagnostics.put("BUILDINGS_WITHOUT_MAPPED_ENTRANCES",buildings.stream().filter(b->b.entrances.isEmpty()).count());
    }
    private static boolean isBuilding(Map<String,String> t){return t.containsKey("building")&&!Set.of("no","entrance").contains(t.get("building"));}
    public static String address(Map<String,String> t){return (t.getOrDefault("addr:street",t.getOrDefault("addr:place",""))+" "+t.getOrDefault("addr:housenumber","")).trim();}
}
