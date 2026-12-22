package org.yomgaq.urmanrun;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** Reproducible verification using the documented public Navi client protocol (Buscrawl). */
final class Navi {
 static final ObjectMapper J=Barabus.J;
 static final String SITE="https://navi.kazantransport.ru", RPC=SITE+"/api/rpc.php";
 static final ZoneId MOSCOW=ZoneId.of("Europe/Moscow");
 static final int LAG=1800;
 final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
 long id,last;String sid;
 Navi()throws Exception{sid=rpc("startSession",J.createObjectNode()).path("sid").asText();if(sid.isBlank())throw new IllegalStateException("No Navi session");}
 JsonNode rpc(String method,ObjectNode params)throws Exception{
   long request=++id;if(request%7==0)request=++id;long ts=Math.max(Instant.now().getEpochSecond(),last+1);if(ts%10==0||ts%10==3||ts%10==7)ts++;last=ts;String url=RPC;
   if(sid!=null){params.put("sid",sid);String h=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest((method+"~kazan~"+request+"~"+sid).getBytes(StandardCharsets.UTF_8)));params.put("magic",h.substring(16,24));url+="?m="+h.substring(0,8)+"-"+h.substring(8,12)+"-"+h.substring(12,16)+"-"+h.substring(24,28)+"-"+h.substring(28);}
   ObjectNode body=J.createObjectNode().put("jsonrpc","2\u20242").put("method",method).put("ts",ts).put("id",request);body.set("params",params);
   var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(45)).header("Origin",SITE).header("Referer",SITE+"/index.html").header("User-Agent","Mozilla/5.0").header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(J.writeValueAsString(body))).build();
   var response=client.send(req,HttpResponse.BodyHandlers.ofString());if(response.statusCode()!=200)throw new IllegalStateException(method+" HTTP "+response.statusCode());JsonNode data=J.readTree(response.body());if(data.hasNonNull("error")||!data.has("result"))throw new IllegalStateException(method+" returned no result");return data.get("result");
 }
 static boolean mode(JsonNode n){return Set.of("1","2","3").contains(n.path("tt_id").asText());}
 static boolean recent(String time,ZonedDateTime now){try{ZonedDateTime t=ZonedDateTime.of(now.toLocalDate(),LocalTime.parse(time),MOSCOW);return Math.min(Math.abs(Duration.between(t,now).toSeconds()),Math.min(Math.abs(Duration.between(t.minusDays(1),now).toSeconds()),Math.abs(Duration.between(t.plusDays(1),now).toSeconds())))<=LAG;}catch(Exception e){return false;}}
 static boolean hasDeparture(JsonNode schedule){for(JsonNode stop:schedule.path("stopList"))for(JsonNode hour:stop.path("hours"))if(hour.path("minutes").isArray()&&!hour.path("minutes").isEmpty())return true;return false;}
 static void fetch(Path file)throws Exception{
   Navi api=new Navi();ZonedDateTime now=ZonedDateTime.now(MOSCOW);String date=now.toLocalDate().toString();
   JsonNode units=api.rpc("getUnitsInRect",J.createObjectNode().put("minlat",ArchiveBox.S).put("maxlat",ArchiveBox.N).put("minlong",ArchiveBox.W).put("maxlong",ArchiveBox.E));
   Map<String,Integer> observed=new TreeMap<>();for(JsonNode u:units)if(mode(u)&&recent(u.path("u_timenav").asText(),now))observed.merge(u.path("mr_id").asText(),1,Integer::sum);
   SortedSet<String> candidates=new TreeSet<>(observed.keySet());JsonNode districts=api.rpc("getOkatoList",J.createObjectNode());
   if(!districts.isArray()||districts.isEmpty())throw new IllegalStateException("No public route districts");
   for(JsonNode district:districts)for(JsonNode t:api.rpc("getTransTypeTree",J.createObjectNode().put("ok_id",district.path("ok_id").asText())))if(mode(t))for(JsonNode r:t.path("routes"))candidates.add(r.path("mr_id").asText());
   ObjectNode result=J.createObjectNode().put("source",SITE+"/index.html").put("observedAt",now.toString()).put("vehicleLagLimitSeconds",LAG).put("candidateCount",candidates.size());ArrayNode routes=result.putArray("routes"),unverified=result.putArray("unverified");
   for(String i:candidates){
     try{
       ObjectNode route=(ObjectNode)api.rpc("getRoute",J.createObjectNode().put("mr_id",i));if(!mode(route)||route.path("races").isEmpty())throw new IllegalStateException("No current trace");
       if(observed.containsKey(i))route.put("evidence","vehicle-observed").put("observations",observed.get(i));
       else{
         ArrayNode confirmed=J.createArrayNode();
         for(JsonNode race:api.rpc("getRaceTree",J.createObjectNode().put("mr_id",i).put("data",date))){
           String kind=race.path("rl_racetype").asText();
           JsonNode sched=api.rpc("getRaspisanie",J.createObjectNode().put("mr_id",i).put("data",date).put("rl_racetype",kind).put("rc_kkp","").put("st_id",0));
           if(hasDeparture(sched))confirmed.add(kind);
         }
         if(confirmed.isEmpty())throw new IllegalStateException("No departure timetable today");
         route.put("evidence","schedule-confirmed-today").put("observations",0);route.set("scheduledRaces",confirmed);
         Set<String> kinds=new HashSet<>();confirmed.forEach(x->kinds.add(x.asText()));ArrayNode filtered=J.createArrayNode();for(JsonNode x:route.path("races"))if(kinds.contains(x.path("rl_racetype").asText()))filtered.add(x);route.set("races",filtered);
       }
       routes.add(route);System.out.println("Verified "+i+" "+route.path("evidence").asText());
     }catch(Exception ex){unverified.addObject().put("route",i).put("reason",ex.getMessage());}
     Thread.sleep(200);
   }
   result.put("verifiedRoutes",routes.size());if(routes.isEmpty()||routes.size()<candidates.size()*.8)throw new IllegalStateException("Insufficient current confirmation; preserve prior published map");
   J.writeValue(file.toFile(),result);
 }
}
