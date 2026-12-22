package org.yomgaq.urmanrun;
import java.util.*;
/** Fixed analysis window of the September 2025 archive, in WGS84.
 * Clip each consecutive OSM segment before sampling or attaching turn states.
 * A null separator represents an excursion outside the window, never a shortcut.
 */
final class ArchiveBox {
  static final double S=55.5569494, W=48.7235616, N=55.9538704, E=49.4521040;
  static boolean enabled;
  static boolean inside(Walk.V p) {
    return p != null && p.lon>=W && p.lon<=E && p.lat>=S && p.lat<=N;
  }
  static Walk.V offset(double lat,double lon) {
    if (!enabled) return new Walk.V(lat,lon);
    return new Walk.V(Math.max(S,Math.min(N,lat)), Math.max(W,Math.min(E,lon)));
  }
  private static Walk.V point(Walk.V a,Walk.V b,double t) {
    if (t<=0 && inside(a)) return a;
    if (t>=1 && inside(b)) return b;
    Walk.V p=offset(a.lat+t*(b.lat-a.lat),a.lon+t*(b.lon-a.lon));
    // A clipped end is not evidence for a new at-grade crossing.
    p.noInference=true;
    return p;
  }
  // Intersect the parameter interval of the segment with one coordinate slab.
  private static boolean slab(double a,double b,double min,double max,double[] interval) {
    if (a==b) return min<=a && a<=max;
    double u=(min-a)/(b-a),v=(max-a)/(b-a);
    interval[0]=Math.max(interval[0],Math.min(u,v));
    interval[1]=Math.min(interval[1],Math.max(u,v));
    return interval[0]<interval[1];
  }
  static List<Walk.V> clip(List<Walk.V> path) {
    if (!enabled || path.stream().allMatch(ArchiveBox::inside)) return path;
    List<Walk.V> result=new ArrayList<>();
    for (int i=1;i<path.size();i++) {
      Walk.V a=path.get(i-1),b=path.get(i);
      if (a==null || b==null || a==b) continue;
      double[] t={0,1};
      if (!slab(a.lon,b.lon,W,E,t) || !slab(a.lat,b.lat,S,N,t)) continue;
      Walk.V start=point(a,b,t[0]),end=point(a,b,t[1]);
      if (result.isEmpty()) result.add(start);
      else if (result.get(result.size()-1)!=start) {
        result.add(null);
        result.add(start);
      }
      result.add(end);
    }
    return result;
  }
  static void verify(List<Walk.V> nodes) {
    if (!enabled) return;
    if (nodes.isEmpty()) throw new IllegalStateException("No graph inside archive bounds");
    for (Walk.V v:nodes) if (!inside(v))
      throw new IllegalStateException("Outside archive bounds: "+v.lat+","+v.lon);
    System.out.printf("Box %.7f %.7f %.7f %.7f vertices %d%n",S,W,N,E,nodes.size());
  }
}
