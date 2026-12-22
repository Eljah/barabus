package org.yomgaq.urmanrun;
import java.util.*;
import static org.yomgaq.urmanrun.Barabus.*;
final class SelfTest {
 static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
 static void run(){
   // Reverse Dijkstra: a legal directed path to a source, a deliberately disconnected vertex,
   // and a shorter road-only connection that must disappear in the strict sidewalk bit.
   Walk.vs.clear();for(int i=0;i<5;i++)new Walk.V(55.8,49.0+i*.001).index();
   Network graph=new Network(List.of(new Arc(0,1,40,15),new Arc(1,2,60,15),new Arc(0,2,20,1),new Arc(2,3,60,15)),5,new int[]{0,1,2,3,4});
   var result=graph.search(List.of(new Seed(2,5,0)),1);
   check(result.d()[0]==25&&result.root()[0]==0,"full shortest distance");
   check(!Double.isFinite(result.d()[3])&&!Double.isFinite(result.d()[4]),"reverse graph and disconnected");
   var strict=graph.search(List.of(new Seed(2,5,0)),8);
   check(strict.d()[0]==105&&strict.parent()[0]==1,"restricted profile");
   check(bucket(500)==5&&bucket(500.01)==6,"threshold boundary");
   var segments=new ArrayList<Tiles.Mark>();Tiles.split(segments,49,55.8,49.001,55.8,550,450,10);
   check(segments.size()==2&&segments.get(0).priority()!=segments.get(1).priority(),"norm line split");
   System.out.println("Reverse shortest path, profile mask, direction, threshold and rendered split checks passed.");
 }
}
