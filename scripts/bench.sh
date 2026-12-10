#!/usr/bin/env bash
# In-JVM engine bench for the typing-at-the-end scenario. Run inside `nix develop`,
# like ci-local.sh: scripts/bench.sh typing
set -euo pipefail

repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"
export TMPDIR="$repo_root/.tmp"
mkdir -p "$TMPDIR"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$TMPDIR -XX:-UsePerfData"

if [ "$#" -gt 0 ]; then
  ./gradlew --console=plain :engine:bench -Pbench="$1"
else
  ./gradlew --console=plain :engine:bench
fi
