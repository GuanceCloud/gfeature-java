#!/bin/sh
set -eu

cd "$(dirname "$0")/.."
fixtures=.
if [ ! -d testdata ]; then fixtures=..; fi
mvn -q "-Dgfeature.root=$(cd "$fixtures" && pwd)" verify
