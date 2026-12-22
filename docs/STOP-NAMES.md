# Локализация остановок / Stop-name localisation

The static frontend dictionary is `site/stop-names.json`. It is keyed by the original Navi stop ID; it does not change the pedestrian graph, transport verification, stop coordinates, interval geometry or calculated tiles. The three-language map loads it from its own static directory. If the file fails to load, the originally calculated names remain available.

Data sources are the pinned route JSON (Navi `st_title`, `st_title_en`) and the pinned OpenStreetMap PBF (`name:tt` of a stop node or way, ODbL). Input SHA-256 hashes and the route snapshot timestamp are in the dictionary. Each matched Tatar entry stores the OSM type and ID, matched Russian name, verbatim Tatar tag and distance. A Navi position suffix -1/-2 is retained in the displayed name; the verbatim OSM name remains in `osm.nameTt`. Unmatched or ambiguous Tatar names are not invented; Russian is shown instead. English uses the original Navi Latin transliteration, falling back to Russian if absent.

The generator normalises abbreviations, order of street type words, case, ё/е and punctuation, checks compatible street types, and requires a matched name within 150 m of the active stop. For a stop ending in -1 or -2 it also tries the base name if the exact attempt has no candidates. All candidate Tatar values must agree. If they conflict, alternatives are retained for review and no Tatar display name is assigned. The matched OSM name is not necessarily the officially approved Tatar name.

Snapshot results (2026-12-22): 1,430 positions inside the walking study area, 1,427 non-empty Navi Latin names, 664 Tatar mappings (304 exact, 360 base-name); 17 conflicting, 749 unmatched. Ten further Navi positions outside the study area are included for interval endpoints, with their original and Latin names; the complete dictionary contains 1,440 positions, 1,437 Latin names, and 664 Tatar mappings. The extra entries carry `outsideStudyArea: true` and do not change the walking statistics.

Regenerate independently of the map calculations:
```sh
mvn -B package
mkdir -p build
cat data/snapshot/kazan.pbf.part-* > build/kazan.osm.pbf
gzip -dc data/current-routes.json.gz > build/routes.json
java -Xmx3g -jar target/barabus.jar stop-names build/kazan.osm.pbf build/routes.json site/stop-names.json
node tests/stop-names.test.js
```

The exact input hash values must match `data/source.json` for the frozen publication. The Maven command `mvn verify` includes the matching unit tests.
