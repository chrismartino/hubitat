#!/usr/bin/env bash
# Compiles every .groovy file and runs tests/*Test.groovy in the Groovy version Hubitat uses. Needs Docker.
set -euo pipefail
cd "$(dirname "$0")/.."
docker run --rm --network none -v "$PWD:/repo:ro" -w /repo groovy:2.4-jdk8 bash -c '
  set -e
  out=$(mktemp -d)
  find . -name "*.groovy" -not -path "./tests/*" -print0 | xargs -0 groovyc -d "$out"
  echo "compile: ok"
  for t in tests/*Test.groovy; do groovy "$t"; done
'
