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
  --wait-timeout <seconds>         Max wait on first-ever kb423.kb-java publish (default: 900; skipped if prior version exists)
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

classify_registry_error() {
    local output="$1"
    node -e '
        const raw = process.argv[1] || "";
        const text = raw.toLowerCase();
        if (/\b(401|403)\b|unauthorized|forbidden|access denied|not authorized|personal access token|invalid token|oidc|jwt|permission|tf400813/.test(text)) {
            console.log("AUTH_FAILED");
        } else if (/\b409\b|already exists|version .* already|duplicate version/.test(text)) {
            console.log("VERSION_CONFLICT");
        } else if (/\b(429|500|502|503|504)\b|service unavailable|bad gateway|gateway timeout|too many requests|econnrefused|enotfound|etimedout|econnreset|ehostunreach|socket hang up|network|fetch failed|unable to get local issuer/.test(text)) {
            console.log("SERVICE_UNAVAILABLE");
        } else if (/\b400\b|validation|invalid|malformed|manifest|extensiondependencies|missing required|package\.json|bad request/.test(text)) {
            console.log("VALIDATION_FAILED");
        } else if (/\b404\b|not found|does not exist/.test(text)) {
            console.log("NOT_FOUND");
        } else {
            console.log("UNKNOWN_ERROR");
        }
    ' "$output"
}

# Echoes one of: VERSION_EXISTS | EXTENSION_EXISTS | NOT_FOUND | AUTH_FAILED | SERVICE_UNAVAILABLE | QUERY_ERROR
# Sets LAST_REGISTRY_OUTPUT with raw vsce output for diagnostics.
LAST_REGISTRY_OUTPUT=""
query_marketplace_status() {
    local ext_name="$1"
    local target_ver="$2"
    local out=""
    local rc=0

    out="$("${VSCE_CMD[@]}" show "$PUBLISHER.$ext_name" --json 2>&1)" || rc=$?
    LAST_REGISTRY_OUTPUT="$out"

    if [[ $rc -eq 0 ]]; then
        local parsed=""
        parsed="$(node -e '
            const raw = process.argv[1] || "";
            const target = process.argv[2] || "";
            try {
                const start = raw.indexOf("{");
                const data = JSON.parse(start >= 0 ? raw.slice(start) : raw);
                const versions = Array.isArray(data.versions) ? data.versions.map(v => v.version) : [];
                if (versions.includes(target)) {
                    console.log("VERSION_EXISTS");
                } else if (versions.length > 0) {
                    console.log("EXTENSION_EXISTS");
                } else {
                    console.log("NOT_FOUND");
                }
            } catch {
                console.log("QUERY_ERROR");
            }
        ' "$out" "$target_ver")"
        echo "$parsed"
        return 0
    fi

    local kind
    kind="$(classify_registry_error "$out")"
    case "$kind" in
        NOT_FOUND)           echo "NOT_FOUND" ;;
        AUTH_FAILED)         echo "AUTH_FAILED" ;;
        SERVICE_UNAVAILABLE) echo "SERVICE_UNAVAILABLE" ;;
        *)                   echo "QUERY_ERROR" ;;
    esac
}

# Echoes one of: VERSION_EXISTS | NOT_FOUND | AUTH_FAILED | SERVICE_UNAVAILABLE | QUERY_ERROR
query_ovsx_status() {
    local ext_name="$1"
    local target_ver="$2"
    local res=""
    res="$(node -e '
        const [pub, ext, ver] = process.argv.slice(1);
        const url = `https://open-vsx.org/api/${encodeURIComponent(pub)}/${encodeURIComponent(ext)}/${encodeURIComponent(ver)}`;
        fetch(url)
          .then(async r => {
            const body = await r.text();
            if (r.status === 404) {
              console.log("NOT_FOUND");
              return;
            }
            if (r.status === 401 || r.status === 403) {
              console.log("AUTH_FAILED:" + r.status + " " + body.slice(0, 200));
              return;
            }
            if (r.status === 429 || r.status >= 500) {
              console.log("SERVICE_UNAVAILABLE:" + r.status + " " + body.slice(0, 200));
              return;
            }
            if (!r.ok) {
              console.log("QUERY_ERROR:" + r.status + " " + body.slice(0, 200));
              return;
            }
            try {
              const data = JSON.parse(body);
              if (data && !data.error && data.version === ver) {
                console.log("VERSION_EXISTS");
              } else {
                console.log("NOT_FOUND");
              }
            } catch {
              console.log("QUERY_ERROR:invalid JSON from Open VSX");
            }
          })
          .catch(err => {
            console.log("SERVICE_UNAVAILABLE:" + (err && err.message ? err.message : String(err)));
          });
    ' "$PUBLISHER" "$ext_name" "$target_ver")"
    LAST_REGISTRY_OUTPUT="$res"
    echo "${res%%:*}"
}

wait_for_marketplace_java_first_publish() {
    if [[ "$DRY_RUN" == true ]]; then
        log "[dry-run] First-ever publish of $PUBLISHER.kb-java: would poll until indexed (timeout=${WAIT_TIMEOUT}s)"
        return 0
    fi

    local elapsed=0
    local interval=10
    local consecutive_errors=0
    log "[WAITING_FIRST_INDEX] First-ever publish of $PUBLISHER.kb-java@$VERSION; waiting for initial Marketplace listing..."
    while (( elapsed < WAIT_TIMEOUT )); do
        local st
        st="$(query_marketplace_status "kb-java" "$VERSION")"
        case "$st" in
            VERSION_EXISTS|EXTENSION_EXISTS)
                log "[INDEXED] $PUBLISHER.kb-java is now live on Marketplace."
                return 0
                ;;
            AUTH_FAILED)
                echo "[publish] [STATUS=AUTH_FAILED] Marketplace query rejected while checking $PUBLISHER.kb-java." >&2
                echo "$LAST_REGISTRY_OUTPUT" >&2
                return 1
                ;;
            SERVICE_UNAVAILABLE|QUERY_ERROR)
                consecutive_errors=$((consecutive_errors + 1))
                echo "[publish] [STATUS=$st] Marketplace query failed ($consecutive_errors/3): $LAST_REGISTRY_OUTPUT" >&2
                if (( consecutive_errors >= 3 )); then
                    echo "[publish] [STATUS=$st] Aborting wait due to repeated Marketplace errors." >&2
                    return 1
                fi
                ;;
            NOT_FOUND)
                consecutive_errors=0
                ;;
        esac
        sleep "$interval"
        elapsed=$((elapsed + interval))
        log "[WAITING_FIRST_INDEX] Still waiting for initial $PUBLISHER.kb-java listing (${elapsed}s/${WAIT_TIMEOUT}s)..."
    done

    echo "[publish] [STATUS=WAIT_TIMEOUT] Timed out waiting for first-ever $PUBLISHER.kb-java listing after ${WAIT_TIMEOUT}s." >&2
    if [[ -t 0 ]]; then
        read -r -p "Press Enter once $PUBLISHER.kb-java is Verified on Marketplace to continue (or Ctrl+C to abort): "
    else
        return 1
    fi
}

publish_marketplace_one() {
    local ext_name="$1"
    local vsix="$2"
    local pre_status="$3"
    shift 3
    local auth_args=("$@")

    if [[ "$DRY_RUN" == true ]]; then
        log "[dry-run] Publishing $(basename "$vsix") to VS Code Marketplace (pre_status=$pre_status)..."
        printf '[dry-run]'
        printf ' %q' "${VSCE_CMD[@]}" publish --packagePath "$vsix"
        if [[ "$USE_OIDC" == true ]]; then
            printf ' --oidc'
        elif [[ -n "${VSCE_PAT:-}" ]]; then
            printf ' -p ***'
        fi
        printf '\n'
        return 0
    fi

    case "$pre_status" in
        VERSION_EXISTS)
            log "[STATUS=SKIPPED_ALREADY_PUBLISHED] $PUBLISHER.$ext_name@$VERSION is already live on VS Code Marketplace; skipping."
            return 10
            ;;
        AUTH_FAILED|SERVICE_UNAVAILABLE|QUERY_ERROR)
            echo "[publish] [STATUS=$pre_status] Failed to query VS Code Marketplace for $PUBLISHER.$ext_name before publish." >&2
            echo "$LAST_REGISTRY_OUTPUT" >&2
            return 1
            ;;
    esac

    local attempt=1
    local max_attempts=3
    while (( attempt <= max_attempts )); do
        log "Publishing $(basename "$vsix") to VS Code Marketplace (attempt $attempt/$max_attempts)..."
        local out=""
        local rc=0
        out="$("${VSCE_CMD[@]}" publish --packagePath "$vsix" "${auth_args[@]}" 2>&1)" || rc=$?
        if [[ -n "$out" ]]; then
            printf '%s\n' "$out"
        fi
        if [[ $rc -eq 0 ]]; then
            log "[STATUS=ACCEPTED_FOR_VERIFICATION] $PUBLISHER.$ext_name@$VERSION uploaded to VS Code Marketplace."
            return 0
        fi

        local err_kind
        err_kind="$(classify_registry_error "$out")"
        case "$err_kind" in
            SERVICE_UNAVAILABLE)
                echo "[publish] [STATUS=SERVICE_UNAVAILABLE] Marketplace transient/network error publishing $PUBLISHER.$ext_name@$VERSION (attempt $attempt/$max_attempts)." >&2
                if (( attempt < max_attempts )); then
                    local backoff=$((attempt * 5))
                    log "Retrying in ${backoff}s..."
                    sleep "$backoff"
                    attempt=$((attempt + 1))
                    continue
                fi
                return 1
                ;;
            AUTH_FAILED)
                echo "[publish] [STATUS=AUTH_FAILED] Authentication/authorization failed publishing $PUBLISHER.$ext_name@$VERSION (check OIDC/PAT)." >&2
                return 1
                ;;
            VERSION_CONFLICT)
                echo "[publish] [STATUS=VERSION_CONFLICT] $PUBLISHER.$ext_name@$VERSION already exists or is pending verification on Marketplace." >&2
                return 1
                ;;
            VALIDATION_FAILED)
                echo "[publish] [STATUS=VALIDATION_FAILED] Marketplace rejected VSIX/manifest for $PUBLISHER.$ext_name@$VERSION." >&2
                return 1
                ;;
            *)
                echo "[publish] [STATUS=PUBLISH_FAILED] vsce publish failed for $PUBLISHER.$ext_name@$VERSION (exit=$rc)." >&2
                return 1
                ;;
        esac
    done
    return 1
}

publish_marketplace() {
    resolve_vsce
    local auth_args=()
    if [[ "$USE_OIDC" == true ]]; then
        auth_args=(--oidc)
    elif [[ -n "${VSCE_PAT:-}" ]]; then
        auth_args=(-p "$VSCE_PAT")
    fi

    local java_status="UNKNOWN"
    if [[ "$DRY_RUN" == true ]]; then
        java_status="DRY_RUN"
    else
        java_status="$(query_marketplace_status "kb-java" "$VERSION")"
        log "Marketplace pre-check for $PUBLISHER.kb-java@$VERSION: $java_status"
    fi

    local java_rc=0
    publish_marketplace_one "kb-java" "$VSIX_JAVA" "$java_status" "${auth_args[@]}" || java_rc=$?
    if [[ $java_rc -eq 0 ]]; then
        if [[ "$java_status" == "EXTENSION_EXISTS" ]]; then
            log "[STATUS=SKIP_WAIT] $PUBLISHER.kb-java already has a live prior version on Marketplace; extensionDependencies check is satisfied without waiting."
        elif [[ "$java_status" == "NOT_FOUND" ]]; then
            wait_for_marketplace_java_first_publish
        fi
    elif [[ $java_rc -ne 10 ]]; then
        return "$java_rc"
    fi

    local ext_name vsix ext_status ext_rc
    for pair in "kb-gradle:$VSIX_GRADLE" "kb-maven:$VSIX_MAVEN"; do
        ext_name="${pair%%:*}"
        vsix="${pair#*:}"
        if [[ "$DRY_RUN" == true ]]; then
            ext_status="DRY_RUN"
        else
            ext_status="$(query_marketplace_status "$ext_name" "$VERSION")"
            log "Marketplace pre-check for $PUBLISHER.$ext_name@$VERSION: $ext_status"
        fi
        ext_rc=0
        publish_marketplace_one "$ext_name" "$vsix" "$ext_status" "${auth_args[@]}" || ext_rc=$?
        if [[ $ext_rc -ne 0 && $ext_rc -ne 10 ]]; then
            return "$ext_rc"
        fi
    done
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
        if [[ "$DRY_RUN" == true ]]; then
            log "[dry-run] Publishing $(basename "$vsix") to Open VSX..."
            printf '[dry-run]'
            printf ' %q' "${OVSX_CMD[@]}" publish "$vsix" -p '***'
            printf '\n'
            continue
        fi

        local ovsx_status
        ovsx_status="$(query_ovsx_status "$ext_name" "$VERSION")"
        log "Open VSX pre-check for $PUBLISHER.$ext_name@$VERSION: $ovsx_status"
        case "$ovsx_status" in
            VERSION_EXISTS)
                log "[STATUS=SKIPPED_ALREADY_PUBLISHED] $PUBLISHER.$ext_name@$VERSION is already live on Open VSX; skipping."
                continue
                ;;
            AUTH_FAILED|SERVICE_UNAVAILABLE|QUERY_ERROR)
                echo "[publish] [STATUS=$ovsx_status] Failed to query Open VSX for $PUBLISHER.$ext_name: $LAST_REGISTRY_OUTPUT" >&2
                return 1
                ;;
        esac

        local attempt=1
        local max_attempts=3
        while (( attempt <= max_attempts )); do
            log "Publishing $(basename "$vsix") to Open VSX (attempt $attempt/$max_attempts)..."
            local out=""
            local rc=0
            out="$("${OVSX_CMD[@]}" publish "$vsix" -p "$OVSX_PAT" 2>&1)" || rc=$?
            if [[ -n "$out" ]]; then
                printf '%s\n' "$out"
            fi
            if [[ $rc -eq 0 ]]; then
                log "[STATUS=PUBLISHED] $PUBLISHER.$ext_name@$VERSION published to Open VSX."
                break
            fi

            local err_kind
            err_kind="$(classify_registry_error "$out")"
            if [[ "$err_kind" == "SERVICE_UNAVAILABLE" && $attempt -lt $max_attempts ]]; then
                local backoff=$((attempt * 5))
                echo "[publish] [STATUS=SERVICE_UNAVAILABLE] Open VSX transient error (attempt $attempt/$max_attempts); retrying in ${backoff}s..." >&2
                sleep "$backoff"
                attempt=$((attempt + 1))
                continue
            fi
            echo "[publish] [STATUS=$err_kind] Open VSX publish failed for $PUBLISHER.$ext_name@$VERSION (exit=$rc)." >&2
            return 1
        done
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
