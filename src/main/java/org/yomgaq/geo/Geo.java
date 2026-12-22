package org.yomgaq.geo;

import java.util.*;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.yomgaq.osm.OsmData;

/** WGS84 <-> UTM zone 39N (EPSG:32639), the zone containing Kazan. */
public final class Geo {
    public static final GeometryFactory GF=new GeometryFactory(new PrecisionModel(),4326);
    private static final double A=6378137.0,E2=0.0066943799901413165,K0=.9996,LON0=Math.toRadians(51);
    private Geo(){}
    public static Coordinate xy(double lon,double lat) {
        double p=Math.toRadians(lat), l=Math.toRadians(lon), ep=E2/(1-E2);
        double sin=Math.sin(p),cos=Math.cos(p),tan=Math.tan(p),n=A/Math.sqrt(1-E2*sin*sin),t=tan*tan,c=ep*cos*cos,b=cos*(l-LON0);
        double m=A*((1-E2/4-3*E2*E2/64-5*E2*E2*E2/256)*p-(3*E2/8+3*E2*E2/32+45*E2*E2*E2/1024)*Math.sin(2*p)+(15*E2*E2/256+45*E2*E2*E2/1024)*Math.sin(4*p)-(35*E2*E2*E2/3072)*Math.sin(6*p));
        double x=500000+K0*n*(b+(1-t+c)*Math.pow(b,3)/6+(5-18*t+t*t+72*c-58*ep)*Math.pow(b,5)/120);
        double y=K0*(m+n*tan*(b*b/2+(5-t+9*c+4*c*c)*Math.pow(b,4)/24+(61-58*t+t*t+600*c-330*ep)*Math.pow(b,6)/720));
        return new Coordinate(x,y);
    }
    public static Coordinate lonLat(double x,double y) {
        double ep=E2/(1-E2),e1=(1-Math.sqrt(1-E2))/(1+Math.sqrt(1-E2));
        double mu=(y/K0)/(A*(1-E2/4-3*E2*E2/64-5*E2*E2*E2/256));
        double p=mu+(3*e1/2-27*Math.pow(e1,3)/32)*Math.sin(2*mu)+(21*e1*e1/16-55*Math.pow(e1,4)/32)*Math.sin(4*mu)+(151*Math.pow(e1,3)/96)*Math.sin(6*mu)+(1097*Math.pow(e1,4)/512)*Math.sin(8*mu);
        double sin=Math.sin(p),cos=Math.cos(p),tan=Math.tan(p),n=A/Math.sqrt(1-E2*sin*sin),r=A*(1-E2)/Math.pow(1-E2*sin*sin,1.5),t=tan*tan,c=ep*cos*cos,d=(x-500000)/(n*K0);
        double lat=p-(n*tan/r)*(d*d/2-(5+3*t+10*c-4*c*c-9*ep)*Math.pow(d,4)/24+(61+90*t+298*c+45*t*t-252*ep-3*c*c)*Math.pow(d,6)/720);
        double lon=LON0+(d-(1+2*t+c)*Math.pow(d,3)/6+(5-2*c+28*t-3*c*c+8*ep+24*t*t)*Math.pow(d,5)/120)/cos;
        return new Coordinate(Math.toDegrees(lon),Math.toDegrees(lat));
    }
    public static Geometry project(Geometry g){Geometry c=g.copy();c.apply((CoordinateFilter)p->{Coordinate q=xy(p.x,p.y);p.x=q.x;p.y=q.y;});c.geometryChanged();c.setSRID(32639);return c;}
    public static Geometry unproject(Geometry g){Geometry c=g.copy();c.apply((CoordinateFilter)p->{Coordinate q=lonLat(p.x,p.y);p.x=q.x;p.y=q.y;});c.geometryChanged();c.setSRID(4326);return c;}
    public static double distance(double lon1,double lat1,double lon2,double lat2){
        double p1=Math.toRadians(lat1),p2=Math.toRadians(lat2),dp=p2-p1,dl=Math.toRadians(lon2-lon1);
        double h=Math.sin(dp/2)*Math.sin(dp/2)+Math.cos(p1)*Math.cos(p2)*Math.sin(dl/2)*Math.sin(dl/2);
        return 6371008.8*2*Math.atan2(Math.sqrt(h),Math.sqrt(Math.max(0,1-h)));
    }
    public static Point point(double lon,double lat){return GF.createPoint(new Coordinate(lon,lat));}
    public static LineString line(Coordinate a,Coordinate b){return GF.createLineString(new Coordinate[]{a,b});}
    public static LineString line(OsmData data,OsmData.Way w){
        Coordinate[] c=new Coordinate[w.nodes().length];
        for(int i=0;i<c.length;i++){OsmData.Node n=data.nodes.get(w.nodes()[i]);if(n==null)return null;c[i]=new Coordinate(n.lon(),n.lat());}
        return c.length>=2?GF.createLineString(c):null;
    }
    public static Geometry polygon(OsmData data,OsmData.Way w){
        if(w.nodes().length<4||w.nodes()[0]!=w.nodes()[w.nodes().length-1])return null;
        LineString l=line(data,w);if(l==null)return null;
        try{return GeometryFixer.fix(GF.createPolygon(l.getCoordinates()));}catch(IllegalArgumentException ex){return null;}
    }
    public static Map<String,Object> json(Geometry g){
        if(g==null||g.isEmpty())return Map.of("type","GeometryCollection","geometries",List.of());
        if(g instanceof Point p)return Map.of("type","Point","coordinates",coord(p.getCoordinate()));
        if(g instanceof LineString l)return Map.of("type","LineString","coordinates",coords(l.getCoordinates()));
        if(g instanceof Polygon p)return Map.of("type","Polygon","coordinates",rings(p));
        List<Object> parts=new ArrayList<>();
        for(int i=0;i<g.getNumGeometries();i++){
            Geometry part=g.getGeometryN(i);
            if(g instanceof MultiPolygon)parts.add(rings((Polygon)part));
            else if(g instanceof MultiLineString)parts.add(coords(part.getCoordinates()));
            else if(g instanceof MultiPoint)parts.add(coord(part.getCoordinate()));
            else parts.add(json(part));
        }
        if(g instanceof MultiPolygon)return Map.of("type","MultiPolygon","coordinates",parts);
        if(g instanceof MultiLineString)return Map.of("type","MultiLineString","coordinates",parts);
        if(g instanceof MultiPoint)return Map.of("type","MultiPoint","coordinates",parts);
        return Map.of("type","GeometryCollection","geometries",parts);
    }
    private static List<Object> rings(Polygon p){List<Object> a=new ArrayList<>();a.add(coords(p.getExteriorRing().getCoordinates()));for(int i=0;i<p.getNumInteriorRing();i++)a.add(coords(p.getInteriorRingN(i).getCoordinates()));return a;}
    private static List<List<Double>> coords(Coordinate[] c){List<List<Double>> r=new ArrayList<>(c.length);for(Coordinate p:c)r.add(coord(p));return r;}
    private static List<Double> coord(Coordinate c){return List.of(round(c.x,7),round(c.y,7));}
    public static double round(double x,int places){double p=Math.pow(10,places);return Math.round(x*p)/p;}
    public static Map<String,Object> feature(Geometry geometry,Map<String,Object> props){return Map.of("type","Feature","geometry",json(geometry),"properties",props);}
}
