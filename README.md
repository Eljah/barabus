# BARABUS — Казань / Казан / Kazan

Java 17 + Maven. Accessibility to operating surface public transport stops and stop-spacing analysis across the same geographical box as YOMGAQ/sidewalk and UrmanRun.

- Map: https://eljah.github.io/yomgaq/barabus/
- Static result assets: branch [gh-pages](https://github.com/Eljah/barabus/tree/gh-pages) of this repository; Pages URL https://eljah.github.io/barabus/ (requires Pages enabled from gh-pages / root).
- Methods: [site/methods.html](site/methods.html), [repository inventory](docs/REPO-INVENTORY.md).
- Exact input provenance: [data/source.json](data/source.json). OSM data © OpenStreetMap contributors, ODbL. Transit stop coordinates, route geometry and evidence from the city's public Navi portal; no retained vehicle-level telemetry.

## Reproduce the December 2026 snapshot

Install Java 17, Maven and osmium-tool (only converts the pinned PBF into OSM XML for the unchanged upstream parser). Execute `bash reproduce.sh 16`. The Java program performs every graph, shortest path, demand and interval calculation and writes the raster tiles (native z8–16, map overzooms up to z19). The source branch includes immutable split PBF and apartment JSON gzip, plus the confirmed transit snapshot. SHA-256 verification of decompressed inputs is described in data/source.json. Do not replace a snapshot with 'latest' without recording new provenance.

```sh
mvn -B verify
java -jar target/barabus.jar --self-test
java -jar target/barabus.jar routes build/new-routes.json
```

The last command captures fresh evidence using the public Navi JSON RPC (Moscow date, observed vehicle age ≤30 min or nonempty schedule that day). It does not replace the frozen published snapshot. The source graph preserves the four sidewalk profiles and separate directed road comparison from sidewalk/W13, with candidate attachment to actual network vertices ≤30 m without crossing mapped barriers. Weights are divided over distinct entrances; a building with no mapped entrance is approximated at its boundary. Dijkstra assigns each entrance to the closest confirmed stop on the directed graph. Stop colors identify catchments; thickness sums the weight upstream on the predecessor tree. Unreachable demand remains in the denominator. 

Spacing is measured along verified ordered bus/trolleybus/tram route geometry, with KICU eligible OSM axes recognised by geometry and orientation; distances are between ordered projected stop positions. The two variants are per-route and a union of stops on coincident travel-direction road axes. It is a screening result, not a proof of statutory compliance: current planning rules require relevant opposing-direction stops; the nearest single stop, catalog match, access links, road classes and route matching are model approximations. Published routes are verified at snapshot time, not continuously.

## Deployment

Copy site/ to YOMGAQ's gh-pages/barabus/; put build/pages/ in this repository's gh-pages branch. The data path is /barabus/ with a fallback to raw.githubusercontent.com/Eljah/barabus/gh-pages/. No backend, no Dijkstra in the browser. Each pack concatenates independently generated PNG tiles; tiles/<layer>/index.json specifies (pack number, offset, byte size), and details/<key>.parts.json lists the gzip chunks. Access distance PNGs store threshold bands for deterministic recoloring. Stop-spacing uses the same published, precomputed interval geometry (no browser routing) for KICU-style 4px screen-space strokes; selection is bright red/green. The original directed runs are offset 4 screen pixels to the right of travel in both spacing models; click hit-testing uses the same shifted geometry, so opposite directions are selectable independently. Computed metres, stop sequences and tile assets are unchanged. Both modes share the OSM XYZ basemap used by KICU. The former terrestris WMS was removed because promotional QR overlays appeared within its tiles.
