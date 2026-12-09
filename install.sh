#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"

cd "$ROOT/server"
./gradlew packageVsix

cd "$ROOT/extensions"
for ext in kb-workspace kb-java kb-gradle kb-maven; do
    vsix="$ext/$ext-0.1.0.vsix"
    if [[ ! -f "$vsix" ]]; then
        echo "VSIX not found: $vsix" >&2
        exit 1
    fi
    code --install-extension "$vsix" --force
done
