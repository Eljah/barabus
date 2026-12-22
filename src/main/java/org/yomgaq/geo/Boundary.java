package org.yomgaq.geo;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.operation.linemerge.LineMerger;
import org.locationtech.jts.operation.valid.IsValidOp;
import org.yomgaq.osm.OsmData;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A validated OSM relation polygon in WGS84 (x=longitude, y=latitude). */
public final class Boundary {
    public static final long KAZAN_RELATION = 367666L;
    public static final GeometryFactory WGS84 = new GeometryFactory(new PrecisionModel(), 4326);
    private final long relationId;
    private final String name;
    private final Geometry geometry;
    private final PreparedGeometry prepared;
    private final Envelope envelope;
    private final List<Long> subareas;

    public Boundary(long relationId, String name, Geometry geometry) {
        this(relationId, name, geometry, List.of());
    }

    private Boundary(long relationId, String name, Geometry geometry, List<Long> subareas) {
        if (geometry.isEmpty() || geometry.getDimension() != 2) throw new IllegalArgumentException("Boundary must be a non-empty polygon: " + relationId);
        var error = new IsValidOp(geometry).getValidationError();
        if (error != null) throw new IllegalArgumentException("Invalid OSM boundary " + relationId + ": " + error);
        this.relationId = relationId;
        this.name = name;
        this.geometry = geometry;
        this.geometry.setSRID(4326);
        this.prepared = PreparedGeometryFactory.prepare(geometry);
        this.envelope = geometry.getEnvelopeInternal();
        this.subareas = List.copyOf(subareas);
    }

    public long relationId() { return relationId; }
    public String name() { return name; }
    public Geometry geometry() { return geometry; }
    public Envelope envelope() { return new Envelope(envelope); }
    public List<Long> subareaIds() { return subareas; }

    /** Boundary points are included; holes remain excluded. */
    public boolean contains(double longitude, double latitude) {
        return envelope.covers(longitude, latitude) && prepared.covers(WGS84.createPoint(new Coordinate(longitude, latitude)));
    }

    public boolean intersects(Geometry other) {
        return envelope.intersects(other.getEnvelopeInternal()) && prepared.intersects(other);
    }

    public List<Boundary> districts(OsmData data) {
        List<Boundary> result = new ArrayList<>();
        for (long id : subareas) result.add(build(data, id));
        result.sort(java.util.Comparator.comparing(Boundary::name));
        return List.copyOf(result);
    }

    public static Boundary build(OsmData data, long relationId) {
        OsmData.Relation relation = data.relations.get(relationId);
        if (relation == null) throw new IllegalArgumentException("OSM boundary relation is missing: " + relationId);
        String type = relation.tags().get("type");
        if (!"boundary".equals(type) && !"multipolygon".equals(type)) {
            throw new IllegalArgumentException("OSM relation " + relationId + " is not a boundary or multipolygon");
        }
        List<Long> districts = relation.members().stream().filter(m -> "relation".equals(m.type()) && "subarea".equals(m.role())).map(OsmData.Member::ref).distinct().toList();
        Geometry geometry = relationGeometry(data, relationId);
        return new Boundary(relationId, relation.tags().getOrDefault("name", "OSM relation " + relationId), geometry, districts);
    }

    /** Also useful for building multipolygons; inner rings are assigned to their shell. */
    public static Geometry relationGeometry(OsmData data, long relationId) {
        List<LineString> outer = new ArrayList<>(), inner = new ArrayList<>();
        collect(data, relationId, false, new HashSet<>(), outer, inner);
        if (outer.isEmpty()) throw new IllegalArgumentException("Relation " + relationId + " has no outer geometry");
        List<LinearRing> shells = rings(outer, relationId, "outer");
        List<LinearRing> holes = rings(inner, relationId, "inner");
        List<Polygon> shellPolygons = shells.stream().map(WGS84::createPolygon).toList();
        List<List<LinearRing>> assignedHoles = new ArrayList<>();
        for (int i = 0; i < shells.size(); i++) assignedHoles.add(new ArrayList<>());
        for (LinearRing hole : holes) {
            Polygon hp = WGS84.createPolygon(hole);
            int owner = -1;
            double smallestArea = Double.POSITIVE_INFINITY;
            for (int i = 0; i < shellPolygons.size(); i++) {
                Polygon shell = shellPolygons.get(i);
                if (shell.getArea() < smallestArea && shell.covers(hp)) {
                    owner = i;
                    smallestArea = shell.getArea();
                }
            }
            if (owner < 0) throw new IllegalArgumentException("Inner ring is not covered by an outer shell in relation " + relationId);
            assignedHoles.get(owner).add(hole);
        }
        Polygon[] polygons = new Polygon[shells.size()];
        for (int i = 0; i < shells.size(); i++) polygons[i] = WGS84.createPolygon(shells.get(i), assignedHoles.get(i).toArray(LinearRing[]::new));
        Geometry result = polygons.length == 1 ? polygons[0] : WGS84.createMultiPolygon(polygons);
        var error = new IsValidOp(result).getValidationError();
        if (error != null) throw new IllegalArgumentException("Invalid geometry in relation " + relationId + ": " + error);
        result.normalize();
        return result;
    }

    public static Polygon wayPolygon(OsmData data, OsmData.Way way) {
        Coordinate[] coordinates = coordinates(data, way);
        if (coordinates.length < 4 || !coordinates[0].equals2D(coordinates[coordinates.length - 1])) {
            throw new IllegalArgumentException("Way is not a closed polygon: " + way.id());
        }
        Polygon result = WGS84.createPolygon(coordinates);
        var error = new IsValidOp(result).getValidationError();
        if (error != null) throw new IllegalArgumentException("Invalid polygon way " + way.id() + ": " + error);
        return result;
    }

    public static Coordinate[] coordinates(OsmData data, OsmData.Way way) {
        List<Coordinate> coordinates = new ArrayList<>(way.nodes().length);
        Coordinate previous = null;
        for (long nodeId : way.nodes()) {
            OsmData.Node node = data.nodes.get(nodeId);
            if (node == null) throw new IllegalArgumentException("Way " + way.id() + " refers to missing OSM node " + nodeId);
            Coordinate coordinate = new Coordinate(node.lon(), node.lat());
            if (previous == null || !previous.equals2D(coordinate)) coordinates.add(coordinate);
            previous = coordinate;
        }
        return coordinates.toArray(Coordinate[]::new);
    }

    private static void collect(OsmData data, long relationId, boolean invert, Set<Long> stack,
                                List<LineString> outer, List<LineString> inner) {
        if (!stack.add(relationId)) throw new IllegalArgumentException("Cyclic polygon relation: " + relationId);
        OsmData.Relation relation = data.relations.get(relationId);
        if (relation == null) throw new IllegalArgumentException("Missing nested polygon relation: " + relationId);
        for (OsmData.Member member : relation.members()) {
            String role = member.role();
            if (!role.isEmpty() && !"outer".equals(role) && !"inner".equals(role)) continue;
            boolean isInner = invert ^ "inner".equals(role);
            if ("way".equals(member.type())) {
                OsmData.Way way = data.ways.get(member.ref());
                if (way == null) throw new IllegalArgumentException("Boundary " + relationId + " refers to missing OSM way " + member.ref());
                Coordinate[] coordinates = coordinates(data, way);
                if (coordinates.length < 2) throw new IllegalArgumentException("Boundary way is degenerate: " + way.id());
                (isInner ? inner : outer).add(WGS84.createLineString(coordinates));
            } else if ("relation".equals(member.type())) {
                collect(data, member.ref(), isInner, stack, outer, inner);
            }
        }
        stack.remove(relationId);
    }

    @SuppressWarnings("unchecked")
    private static List<LinearRing> rings(List<LineString> fragments, long relationId, String role) {
        if (fragments.isEmpty()) return List.of();
        LineMerger merger = new LineMerger();
        merger.add(fragments);
        Collection<LineString> merged = merger.getMergedLineStrings();
        List<LinearRing> result = new ArrayList<>();
        for (LineString line : merged) {
            if (!line.isClosed() || line.getNumPoints() < 4) {
                throw new IllegalArgumentException("Unclosed " + role + " ring in relation " + relationId + "; complete source references are required");
            }
            result.add(WGS84.createLinearRing(line.getCoordinates()));
        }
        return result;
    }
}
