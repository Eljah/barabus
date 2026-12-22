#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mvn -B package
mkdir -p build/results
cat data/snapshot/kazan.pbf.part-* > build/kazan.osm.pbf
cat data/codificator-geo.json.gz.part-* | gzip -dc > build/codificator.json
gzip -dc data/current-routes.json.gz > build/routes.json
printf '%s  %s\n' '7faecd07e8c6cbf1f431dc2e9b9761ab7f1cf9725ed952f46fca4b7ec8df4fa8' build/kazan.osm.pbf '2e907fc077d4d763932e1f673c29d0d02526de52ca68f3a75fe2f9a3719beb17' build/codificator.json '1ed238ef718056befc7da415c2940b69e9c37ad28a385ebcf5a00e229b440c42' build/routes.json | sha256sum -c -
java -jar target/barabus.jar --self-test
# Frontend-only stop names, no tile regeneration required for this step.
java -Xmx3g -jar target/barabus.jar stop-names build/kazan.osm.pbf build/routes.json site/stop-names.json
# Convert the pinned extract, preserving complete object references. Requires osmium-tool.
osmium cat build/kazan.osm.pbf -o build/kazan.osm.gz --overwrite
cp data/source.json build/results/provenance.json
java -Xmx5g -jar target/barabus.jar walk build/kazan.osm.pbf build/kazan.osm.gz build/codificator.json build/routes.json build/results
java -Xmx5g -jar target/barabus.jar car build/kazan.osm.pbf build/kazan.osm.gz build/codificator.json build/routes.json build/results
java -Xmx5g -jar target/barabus.jar intervals build/kazan.osm.pbf build/routes.json build/results
java -Xmx5g -Djava.awt.headless=true -jar target/barabus.jar tiles build/results build/pages "${1:-16}"
touch build/pages/.nojekyll
