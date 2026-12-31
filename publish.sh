#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
EXTENSIONS_DIR="$ROOT/extensions"
SERVER_DIR="$ROOT/server"

DRY_RUN=false
SKIP_TESTS=false
SKIP_BUILD=false
ALLOW_DIRTY=false
CREATE_TAG=false
USE_OIDC=false
TARGET="marketplace"
WAIT_TIMEOUT=900

usage() {
    cat <<'EOF'
Usage: ./publish.sh [options]

Publish kb-java, kb-gradle, and kb-maven VSIX packages in dependency order
(kb-java first, then kb-gradle & kb-maven).

Options:
  --target <marketplace|ovsx|all>  Publish target (default: marketplace)
  --dry-run                        Verify everything and print publish commands without executing them
  --skip-tests                     Skip Gradle and extension E2E/contract tests
  --skip-build                     Reuse existing VSIX files without running packageVsix
  --allow-dirty                    Allow running with uncommitted git changes
  --tag                            Create and push annotated git tag v<version> before publishing
  --oidc                           Use GitHub Actions Trusted Publishing (--oidc) for VS Code Marketplace
  --wait-timeout <seconds>         Max wait for kb423.kb-java to appear on Marketplace (default: 900)
  -h, --help                       Show this help message

Environment variables:
  VSCE_PAT   Optional Personal Access Token for VS Code Marketplace (otherwise uses `vsce login`)
  OVSX_PAT   Personal Access Token for Open VSX (required when --target is ovsx or all)
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --target)
            TARGET="${2:-}"
            if [[ "$TARGET" != "marketplace" && "$TARGET" != "ovsx" && "$TARGET" != "all" ]]; then
                echo "[publish] Invalid --target: $TARGET (expected: marketplace, ovsx, or all)" >&2
                exit 1
            fi
            shift 2
            ;;
        --dry-run)
            DRY_RUN=true
            shift
            ;;
        --skip-tests)
            SKIP_TESTS=true
            shift
            ;;
        --skip-build)
            SKIP_BUILD=true
            shift
            ;;
        --allow-dirty)
            ALLOW_DIRTY=true
            shift
            ;;
        --tag)
            CREATE_TAG=true
            shift
            ;;
        --oidc)
            USE_OIDC=true
            shift
            ;;
        --wait-timeout)
            WAIT_TIMEOUT="${2:-}"
            if ! [[ "$WAIT_TIMEOUT" =~ ^[0-9]+$ ]]; then
                echo "[publish] Invalid --wait-timeout: $WAIT_TIMEOUT" >&2
                exit 1
            fi
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "[publish] Unknown option: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
done

log() {
    printf '[publish] %s\n' "$*"
}

run_cmd() {
    if [[ "$DRY_RUN" == true ]]; then
        printf '[dry-run]'
        printf ' %q' "$@"
        printf '\n'
    else
        "$@"
    fi
}

read_pkg_field() {
    local pkg_json="$1"
    local field="$2"
    node -e "const p = require(process.argv[1]); console.log(p[process.argv[2]] ?? '');" "$pkg_json" "$field"
}

resolve_vsce() {
    local local_vsce="$EXTENSIONS_DIR/node_modules/.bin/vsce"
    if [[ "$USE_OIDC" == false && -x "$local_vsce" ]]; then
        VSCE_CMD=("$local_vsce")
    else
        VSCE_CMD=("npx" "--yes" "@vscode/vsce@latest")
    fi
}

resolve_ovsx() {
    local local_ovsx="$EXTENSIONS_DIR/node_modules/.bin/ovsx"
    if [[ -x "$local_ovsx" ]]; then
        OVSX_CMD=("$local_ovsx")
    else
        OVSX_CMD=("npx" "--yes" "ovsx")
    fi
}

# 1. Pre-flight: check git working tree
if [[ "$ALLOW_DIRTY" == false ]]; then
    if [[ -n "$(git -C "$ROOT" status --porcelain)" ]]; then
        echo "[publish] Working tree has uncommitted changes. Commit first or pass --allow-dirty." >&2
        git -C "$ROOT" status --short >&2
        exit 1
    fi
fi

# 2. Pre-flight: check publisher & version consistency across all 3 extensions
VERSION="$(read_pkg_field "$EXTENSIONS_DIR/kb-java/package.json" "version")"
PUBLISHER="$(read_pkg_field "$EXTENSIONS_DIR/kb-java/package.json" "publisher")"

if [[ -z "$VERSION" || -z "$PUBLISHER" ]]; then
    echo "[publish] Failed to read version or publisher from extensions/kb-java/package.json" >&2
    exit 1
fi

for ext in kb-gradle kb-maven; do
    ext_ver="$(read_pkg_field "$EXTENSIONS_DIR/$ext/package.json" "version")"
    ext_pub="$(read_pkg_field "$EXTENSIONS_DIR/$ext/package.json" "publisher")"
    if [[ "$ext_ver" != "$VERSION" ]]; then
        echo "[publish] Version mismatch: kb-java=$VERSION, $ext=$ext_ver" >&2
        exit 1
    fi
    if [[ "$ext_pub" != "$PUBLISHER" ]]; then
        echo "[publish] Publisher mismatch: kb-java=$PUBLISHER, $ext=$ext_pub" >&2
        exit 1
    fi
done

log "Release target=$TARGET publisher=$PUBLISHER version=$VERSION dry_run=$DRY_RUN"

if [[ ("$TARGET" == "ovsx" || "$TARGET" == "all") && -z "${OVSX_PAT:-}" && "$DRY_RUN" == false ]]; then
    echo "[publish] OVSX_PAT environment variable is required for Open VSX publishing." >&2
    exit 1
fi

# 3. Build VSIX packages
if [[ "$SKIP_BUILD" == false ]]; then
    log "Building server distributions, R8-shrunk runtime, and VSIX packages..."
    (cd "$SERVER_DIR" && ./gradlew packageVsix --no-daemon)
fi

VSIX_JAVA="$EXTENSIONS_DIR/kb-java/kb-java-$VERSION.vsix"
VSIX_GRADLE="$EXTENSIONS_DIR/kb-gradle/kb-gradle-$VERSION.vsix"
VSIX_MAVEN="$EXTENSIONS_DIR/kb-maven/kb-maven-$VERSION.vsix"

for vsix in "$VSIX_JAVA" "$VSIX_GRADLE" "$VSIX_MAVEN"; do
    if [[ ! -f "$vsix" ]]; then
        echo "[publish] Missing VSIX file: $vsix" >&2
        exit 1
    fi
done

# 4. Run full verification against R8-shrunk runtime
if [[ "$SKIP_TESTS" == false ]]; then
    log "Running backend tests + R8 shrunk runtime tests..."
    (cd "$SERVER_DIR" && ./gradlew test :kb-jvm-server:testShrunkRuntime --no-daemon)

    log "Running extension unit, contract, and shrunk-runtime E2E tests..."
    (
        cd "$EXTENSIONS_DIR"
        npm run test:launch-plan
        npm run test:workspace-bus
        npm run test:contracts
        KB_JVM_SERVER_LIB_DIR="$EXTENSIONS_DIR/kb-java/server/kb-jvm-server/lib" npm run test:e2e
    )
fi

# 5. Optional git tag & push
if [[ "$CREATE_TAG" == true ]]; then
    TAG="v$VERSION"
    if git -C "$ROOT" rev-parse "$TAG" >/dev/null 2>&1; then
        log "Git tag $TAG already exists locally."
    else
        log "Creating annotated git tag $TAG..."
        run_cmd git -C "$ROOT" tag -a "$TAG" -m "Release $TAG"
    fi
    log "Pushing main and tag $TAG to origin..."
    run_cmd git -C "$ROOT" push origin main --follow-tags
fi

marketplace_version_exists() {
    local ext_name="$1"
    local target_ver="$2"
    "${VSCE_CMD[@]}" show "$PUBLISHER.$ext_name" --json 2>/dev/null \
        | node -e '
            const chunks = [];
            process.stdin.on("data", c => chunks.push(c));
            process.stdin.on("end", () => {
              try {
                const data = JSON.parse(Buffer.concat(chunks).toString("utf8"));
                const versions = (data.versions || []).map(v => v.version);
                process.exit(versions.includes(process.argv[1]) ? 0 : 1);
              } catch {
                process.exit(1);
              }
            });
        ' "$target_ver"
}

ovsx_version_exists() {
    local ext_name="$1"
    local target_ver="$2"
    node -e '
        const [pub, ext, ver] = process.argv.slice(1);
        fetch(`https://open-vsx.org/api/${encodeURIComponent(pub)}/${encodeURIComponent(ext)}/${encodeURIComponent(ver)}`)
          .then(async res => {
            if (!res.ok) process.exit(1);
            const data = await res.json();
            process.exit(data && !data.error && data.version === ver ? 0 : 1);
          })
          .catch(() => process.exit(1));
    ' "$PUBLISHER" "$ext_name" "$target_ver"
}

wait_for_marketplace_java() {
    if [[ "$DRY_RUN" == true ]]; then
        log "[dry-run] Would poll Marketplace until $PUBLISHER.kb-java@$VERSION is indexed (timeout=${WAIT_TIMEOUT}s)"
        return 0
    fi

    local elapsed=0
    local interval=10
    log "Waiting for $PUBLISHER.kb-java@$VERSION to become visible on VS Code Marketplace..."
    while (( elapsed < WAIT_TIMEOUT )); do
        if marketplace_version_exists "kb-java" "$VERSION"; then
            log "$PUBLISHER.kb-java@$VERSION is now live on Marketplace."
            return 0
        fi
        sleep "$interval"
        elapsed=$((elapsed + interval))
        log "Still waiting for $PUBLISHER.kb-java@$VERSION (${elapsed}s/${WAIT_TIMEOUT}s)..."
    done

    echo "[publish] Timed out waiting for $PUBLISHER.kb-java@$VERSION on Marketplace." >&2
    if [[ -t 0 ]]; then
        read -r -p "Press Enter once $PUBLISHER.kb-java is Verified on Marketplace to continue (or Ctrl+C to abort): "
    else
        exit 1
    fi
}

publish_marketplace_one() {
    local ext_name="$1"
    local vsix="$2"
    shift 2
    local auth_args=("$@")

    if [[ "$DRY_RUN" == false ]] && marketplace_version_exists "$ext_name" "$VERSION"; then
        log "$PUBLISHER.$ext_name@$VERSION is already live on VS Code Marketplace; skipping."
        return 10
    fi

    log "Publishing $(basename "$vsix") to VS Code Marketplace..."
    if [[ "$DRY_RUN" == true ]]; then
        printf '[dry-run]'
        printf ' %q' "${VSCE_CMD[@]}" publish --packagePath "$vsix"
        if [[ "$USE_OIDC" == true ]]; then
            printf ' --oidc'
        elif [[ -n "${VSCE_PAT:-}" ]]; then
            printf ' -p ***'
        fi
        printf '\n'
    else
        "${VSCE_CMD[@]}" publish --packagePath "$vsix" "${auth_args[@]}"
    fi
    return 0
}

publish_marketplace() {
    resolve_vsce
    local auth_args=()
    if [[ "$USE_OIDC" == true ]]; then
        auth_args=(--oidc)
    elif [[ -n "${VSCE_PAT:-}" ]]; then
        auth_args=(-p "$VSCE_PAT")
    fi

    local java_rc=0
    publish_marketplace_one "kb-java" "$VSIX_JAVA" "${auth_args[@]}" || java_rc=$?
    if [[ $java_rc -eq 0 ]]; then
        wait_for_marketplace_java
    elif [[ $java_rc -ne 10 ]]; then
        return "$java_rc"
    fi

    local ext_rc=0
    publish_marketplace_one "kb-gradle" "$VSIX_GRADLE" "${auth_args[@]}" || ext_rc=$?
    if [[ $ext_rc -ne 0 && $ext_rc -ne 10 ]]; then
        return "$ext_rc"
    fi

    ext_rc=0
    publish_marketplace_one "kb-maven" "$VSIX_MAVEN" "${auth_args[@]}" || ext_rc=$?
    if [[ $ext_rc -ne 0 && $ext_rc -ne 10 ]]; then
        return "$ext_rc"
    fi
}

publish_ovsx() {
    resolve_ovsx
    local entries=(
        "kb-java:$VSIX_JAVA"
        "kb-gradle:$VSIX_GRADLE"
        "kb-maven:$VSIX_MAVEN"
    )
    for entry in "${entries[@]}"; do
        local ext_name="${entry%%:*}"
        local vsix="${entry#*:}"
        if [[ "$DRY_RUN" == false ]] && ovsx_version_exists "$ext_name" "$VERSION"; then
            log "$PUBLISHER.$ext_name@$VERSION is already live on Open VSX; skipping."
            continue
        fi
        log "Publishing $(basename "$vsix") to Open VSX..."
        if [[ "$DRY_RUN" == true ]]; then
            printf '[dry-run]'
            printf ' %q' "${OVSX_CMD[@]}" publish "$vsix" -p '***'
            printf '\n'
        else
            "${OVSX_CMD[@]}" publish "$vsix" -p "$OVSX_PAT"
        fi
    done
}

# 6. Execute publish
if [[ "$TARGET" == "marketplace" || "$TARGET" == "all" ]]; then
    publish_marketplace
fi

if [[ "$TARGET" == "ovsx" || "$TARGET" == "all" ]]; then
    publish_ovsx
fi

log "Done! Published version $VERSION ($TARGET)."
