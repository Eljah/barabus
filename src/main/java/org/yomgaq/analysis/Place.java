package org.yomgaq.analysis;

import java.util.*;
import org.locationtech.jts.geom.Geometry;
import org.yomgaq.graph.Status;
import org.yomgaq.osm.OsmData;

public final class Place {
    public static final class Building {
        public final String id;
        public final Geometry geometry, metric;
        public final Map<String,String> tags;
        public final List<String> entrances=new ArrayList<>();
        public Building(String id,Geometry geometry,Geometry metric,Map<String,String> tags){this.id=id;this.geometry=geometry;this.metric=metric;this.tags=tags;}
    }
    public static final class Entrance {
        public final String id;
        public final OsmData.Node node;
        public final List<String> buildingIds=new ArrayList<>(),reasons=new ArrayList<>();
        public Status status=Status.UNKNOWN;
        public String connection="UNCONNECTED",district="",address="";
        public String buildingAssociation="UNASSOCIATED";
        public int vertex=-1;
        public double connectionDistanceM=0;
        public Entrance(OsmData.Node node){this.node=node;id="node:"+node.id();}
    }
    private Place(){}
}
