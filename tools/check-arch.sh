#!/usr/bin/env bash
set -euo pipefail

# Static checks on Oronix Java sources, the Manifest and the agent docs:
#   1. Package-directory consistency & no wildcard internal imports
#   2. Root Manifest/JNI anchor pinning
#   3. store/ (NixStore) isolation from core/distro/gpu/display/input/x11/portal/platform/desktop/usb/api
#   4. Pure-JVM zero-Android boundary across all pure-JVM classes
#   5. Zero AndroidX & zero legacy AlertDialog/Spinner widgets
#   6. Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE / AccessibilityService)
#   7. Agent docs (AGENTS.md / CLAUDE.md / .agents/maps/*.md budgets, prose wall, liveness & ownership)
# The core/ layering is enforced by the compiler: `make apk` compiles core/ alone.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAVA_ROOT="app/java/today/honkai/oronix"
TEST_ROOT="app/test/today/honkai/oronix"

FAILURES=0

pass() {
    printf '  [PASS] %s\n' "$1"
}

fail() {
    printf '  [FAIL] %s\n' "$1" >&2
    FAILURES=$((FAILURES + 1))
}

# Scan Java files after stripping // comments, /* ... */ block comments, and
# string/char literals, printing "file:line:code" for lines matching regex $1.
scan_java_files() {
    local pat="$1"
    shift
    [ "$#" -eq 0 ] && return 0
    PAT="$pat" awk '
    BEGIN { pat = ENVIRON["PAT"] }
    FNR == 1 { in_bc = 0 }
    {
        line = $0
        n = length(line)
        out = ""
        in_str = 0
        in_chr = 0
        i = 1
        while (i <= n) {
            c = substr(line, i, 1)
            c2 = (i < n) ? substr(line, i, 2) : ""
            if (in_bc) {
                if (c2 == "*/") {
                    in_bc = 0
                    i += 2
                } else {
                    i++
                }
            } else if (in_str) {
                if (c == "\\") {
                    i += 2
                } else {
                    if (c == "\"") in_str = 0
                    i++
                }
            } else if (in_chr) {
                if (c == "\\") {
                    i += 2
                } else {
                    if (c == "\047") in_chr = 0
                    i++
                }
            } else if (c2 == "//") {
                break
            } else if (c2 == "/*") {
                in_bc = 1
                i += 2
            } else if (c == "\"") {
                in_str = 1
                out = out " "
                i++
            } else if (c == "\047") {
                in_chr = 1
                out = out " "
                i++
            } else {
                out = out c
                i++
            }
        }
        if (out ~ pat) {
            printf "%s:%d:%s\n", FILENAME, FNR, out
        }
    }' "$@"
}

echo "=== Oronix architecture checks ==="

mapfile -t ALL_SRC_FILES < <(find "$JAVA_ROOT" -name '*.java' | sort)
ALL_TEST_FILES=()
if [ -d "$TEST_ROOT" ]; then
    mapfile -t ALL_TEST_FILES < <(find "$TEST_ROOT" -name '*.java' | sort)
fi

# ---------------------------------------------------------------------------
# 1. Package-directory consistency & no wildcard internal imports
# ---------------------------------------------------------------------------
c1_err=0
if [ "${#ALL_SRC_FILES[@]}" -eq 0 ]; then
    fail "No Java source files found under $JAVA_ROOT"
    c1_err=1
else
    matches="$(awk '
        FNR == 1 {
            if (NR > 1 && !found) {
                printf "%s: missing package declaration\n", prev_file
            }
            prev_file = FILENAME
            found = 0
        }
        found { next }
        /^[[:space:]]*package[[:space:]]+[a-zA-Z0-9_.]+[[:space:]]*;/ {
            sub(/^[[:space:]]*package[[:space:]]+/, "")
            sub(/[[:space:]]*;.*$/, "")
            pkg = $0
            found = 1
            dir = FILENAME
            sub(/\/[^\/]+$/, "", dir)
            sub(/^app\/(java|test)\//, "", dir)
            gsub(/\//, ".", dir)
            if (pkg != dir) {
                printf "%s: package '\''%s'\'' does not match directory '\''%s'\''\n", FILENAME, pkg, dir
            }
        }
        END {
            if (NR > 0 && !found) {
                printf "%s: missing package declaration\n", prev_file
            }
        }' "${ALL_SRC_FILES[@]}" "${ALL_TEST_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do
            fail "$m"
        done <<< "$matches"
        c1_err=1
    fi
    matches="$(grep -nH -E '^[[:space:]]*import[[:space:]]+(static[[:space:]]+)?today\.honkai\.oronix(\.[a-zA-Z0-9_]+)*\.\*[[:space:]]*;' "${ALL_SRC_FILES[@]}" "${ALL_TEST_FILES[@]}" || true)"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do
            fail "$m (wildcard internal import forbidden)"
        done <<< "$matches"
        c1_err=1
    fi
fi
if [ "$c1_err" -eq 0 ]; then
    pass "[1/7] Package-directory consistency & zero wildcard internal imports (${#ALL_SRC_FILES[@]} app, ${#ALL_TEST_FILES[@]} tests)"
fi

# ---------------------------------------------------------------------------
# 2. Root anchor pinning (6 Manifest anchors + 4 JNI anchors)
# ---------------------------------------------------------------------------
ROOT_ANCHORS=(
    OronixApp
    MainActivity
    ShortcutLaunchActivity
    OronixDocumentsProvider
    OronixClipProvider
    LinuxService
    WaylandServer
    PulseServer
    PtyBridge
    GamepadServer
)
c2_err=0
for cls in "${ROOT_ANCHORS[@]}"; do
    f="$JAVA_ROOT/${cls}.java"
    if [ ! -f "$f" ]; then
        fail "Missing root anchor: $f"
        c2_err=1
    else
        declared_pkg="$(sed -nE 's/^[[:space:]]*package[[:space:]]+([a-zA-Z0-9_.]+)[[:space:]]*;.*$/\1/p' "$f" | head -n 1)"
        if [ "$declared_pkg" != "today.honkai.oronix" ]; then
            fail "Root anchor $f declares package '$declared_pkg' (expected 'today.honkai.oronix')"
            c2_err=1
        fi
    fi
done
if [ "$c2_err" -eq 0 ]; then
    pass "[2/7] Root Manifest/JNI anchor pinning (${#ROOT_ANCHORS[@]} classes in today.honkai.oronix)"
fi

# ---------------------------------------------------------------------------
# 3. store/ (NixStore) isolation from core|distro|gpu|display|input|x11|portal|platform|desktop|usb|api
# ---------------------------------------------------------------------------
c3_err=0
STORE_ISOLATED_FILES=()
for sub in core distro gpu display input x11 portal platform desktop usb api; do
    [ -d "$JAVA_ROOT/$sub" ] || continue
    while IFS= read -r f; do
        STORE_ISOLATED_FILES+=("$f")
    done < <(find "$JAVA_ROOT/$sub" -name '*.java' | sort)
done
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])today\.honkai\.oronix\.store\.' "${STORE_ISOLATED_FILES[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "store/ isolation violation in $m"
    done <<< "$matches"
    c3_err=1
fi
if [ "$c3_err" -eq 0 ]; then
    pass "[3/7] store/ isolation (no imports from core/distro/gpu/display/input/x11/portal/platform/desktop/usb/api)"
fi

# ---------------------------------------------------------------------------
# 4. Pure-JVM zero-Android boundary
# ---------------------------------------------------------------------------
PURE_JVM_MANIFEST="tools/pure-jvm-classes.txt"
PURE_JVM_FILES=()
declare -A pure_jvm_seen=()
c4_err=0
if [ ! -f "$PURE_JVM_MANIFEST" ]; then
    fail "Missing pure-JVM manifest: $PURE_JVM_MANIFEST"
    c4_err=1
else
    while IFS=$' \t\r' read -r f || [ -n "$f" ]; do
        [[ -z "$f" || "$f" == \#* ]] && continue
        if [[ "$f" != "$JAVA_ROOT/"*.java ]]; then
            fail "Invalid pure-JVM source path: $f"
            c4_err=1
        elif [[ -n "${pure_jvm_seen[$f]:-}" ]]; then
            fail "Duplicate pure-JVM class: $f"
            c4_err=1
        elif [ ! -f "$f" ]; then
            fail "Missing pure-JVM class: $f"
            c4_err=1
        else
            pure_jvm_seen[$f]=1
            PURE_JVM_FILES+=("$f")
        fi
    done < "$PURE_JVM_MANIFEST"
    if [ "${#PURE_JVM_FILES[@]}" -eq 0 ]; then
        fail "Empty pure-JVM manifest: $PURE_JVM_MANIFEST"
        c4_err=1
    fi
fi
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])android\.' "${PURE_JVM_FILES[@]}" "${ALL_TEST_FILES[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "Pure-JVM zero-Android violation in $m"
    done <<< "$matches"
    c4_err=1
fi
if [ "$c4_err" -eq 0 ]; then
    pass "[4/7] Pure-JVM zero-Android boundary (${#PURE_JVM_FILES[@]} production, ${#ALL_TEST_FILES[@]} test sources)"
fi

# ---------------------------------------------------------------------------
# 5. Zero AndroidX & zero legacy AlertDialog / Spinner widgets
# ---------------------------------------------------------------------------
c5_err=0
mapfile -t ALL_APP_JAVA < <(find app/java -name '*.java' | sort)
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])(androidx\.|android\.app\.AlertDialog([^A-Za-z0-9_]|$)|android\.widget\.Spinner([^A-Za-z0-9_]|$))' "${ALL_APP_JAVA[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "Forbidden AndroidX/legacy widget reference in $m"
    done <<< "$matches"
    c5_err=1
fi
if [ "$c5_err" -eq 0 ]; then
    pass "[5/7] Zero AndroidX & zero legacy AlertDialog/Spinner widgets"
fi

# ---------------------------------------------------------------------------
# 6. Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE)
# ---------------------------------------------------------------------------
c6_err=0
c6_out="$(python3 - <<'PY'
import sys
import xml.etree.ElementTree as ET

errs = []

try:
    main_root = ET.parse("app/AndroidManifest.xml").getroot()
    for elem in main_root.iter():
        if "AccessibilityService" in elem.tag:
            errs.append("app/AndroidManifest.xml must NOT declare AccessibilityService element")
        for k, v in elem.attrib.items():
            if "BIND_ACCESSIBILITY_SERVICE" in v or "AccessibilityService" in v:
                errs.append(f"app/AndroidManifest.xml must NOT reference {v} in {elem.tag}@{k}")
except Exception as e:
    errs.append(f"Failed to parse app/AndroidManifest.xml: {e}")

for err in errs:
    print(err)
sys.exit(1 if errs else 0)
PY
)" || c6_err=1
if [ -n "$c6_out" ]; then
    while IFS= read -r m; do
        fail "$m"
    done <<< "$c6_out"
fi
if [ "$c6_err" -eq 0 ]; then
    pass "[6/7] Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE / AccessibilityService)"
fi

# ---------------------------------------------------------------------------
# 7. Agent docs (AGENTS.md / CLAUDE.md / .agents/maps/*.md)
# ---------------------------------------------------------------------------
c7_err=0
c7_out="$(python3 "$ROOT_DIR/tools/check-agents.py" --root "$ROOT_DIR" 2>&1)" || c7_err=1
if [ "$c7_err" -ne 0 ]; then
    if [ -n "$c7_out" ]; then
        while IFS= read -r m; do
            fail "$m"
        done <<< "$c7_out"
    else
        fail "[7/7] Agent docs check failed (tools/check-agents.py exited non-zero)"
    fi
else
    pass "[7/7] Agent docs ($c7_out)"
fi

if [ "$FAILURES" -gt 0 ]; then
    printf '=== Architecture checks FAILED (%d violation(s)) ===\n' "$FAILURES" >&2
    exit 1
fi
echo "=== Architecture checks PASSED ==="
