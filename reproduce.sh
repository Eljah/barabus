#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mvn -B package
mkdir -p build/results
cat data/snapshot/kazan.pbf.part-* > build/kazan.osm.pbf
cat data/codificator-geo.json.gz.part-* | gzip -dc > build/codificator.json
gzip -dc data/current-routes.json.gz > build/routes.json
# Convert the pinned extract, preserving complete object references. Requires osmium-tool.
osmium cat build/kazan.osm.pbf -o build/kazan.osm.gz --overwrite
cp data/source.json build/results/provenance.json
java -Xmx5g -jar target/barabus.jar walk build/kazan.osm.pbf build/kazan.osm.gz build/codificator.json build/routes.json build/results
java -Xmx5g -jar target/barabus.jar car build/kazan.osm.pbf build/kazan.osm.gz build/codificator.json build/routes.json build/results
java -Xmx5g -jar target/barabus.jar intervals build/kazan.osm.pbf build/routes.json build/results
java -Xmx5g -Djava.awt.headless=true -jar target/barabus.jar tiles build/results build/pages "${1:-16}"
touch build/pages/.nojekyll
