#!/bin/sh
set -eu
set -f

export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt

if [ "$#" -lt 1 ]; then
  echo 'Usage: nix-profile-op.sh <install|restore-flake|install-store-path|remove> [options]' >&2
  exit 2
fi

OP="$1"
shift

validate_int() {
  case "$1" in
    '') return 1 ;;
    -*)
      _v=${1#-}
      case "$_v" in ''|*[!0-9]*) return 1 ;; esac
      ;;
    *)
      case "$1" in *[!0-9]*) return 1 ;; esac
      ;;
  esac
  return 0
}

validate_store_path() {
  case "$1" in
    /nix/store/*)
      _base=${1#/nix/store/}
      case "$_base" in
        ''|*/*|*" "*) return 1 ;;
      esac
      return 0
      ;;
    *) return 1 ;;
  esac
}

# Installs every target (none contains whitespace) into one new profile generation.
run_profile_install() {
  _targets="$*"
  set -- profile install --max-jobs 0 --offline --option flake-registry ''
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    set -- "$@" --impure
  fi
  if [ "$HAS_PRIO" -eq 1 ]; then
    set -- "$@" --priority "$PRIO"
  fi
  # shellcheck disable=SC2086
  set -- "$@" --profile "$PROF" $_targets
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    NIXPKGS_ALLOW_UNFREE=1 nix "$@"
  else
    nix "$@"
  fi
}

safe_replace_install() {
  OLD_PROF=$(readlink "$PROF" 2>/dev/null || true)
  nix profile remove --profile "$PROF" "$REPLACE_KEY" || true
  rc=0
  run_profile_install "$@" || rc=$?
  if [ "$rc" -ne 0 ]; then
    if [ -n "$OLD_PROF" ] && [ "$(readlink "$PROF" 2>/dev/null || true)" != "$OLD_PROF" ]; then
      nix profile rollback --profile "$PROF" >/dev/null 2>&1 || true
    fi
    exit "$rc"
  fi
}

realise_substituted() {
  nix-store -r --option max-jobs 0 --option always-allow-substitutes true "$1" >/dev/null
}

# Builds the outputs of a derivation on this device; its inputs come from the binary caches.
build_drv_outputs() {
  nix build --max-jobs 1 --no-link --option always-allow-substitutes true "$1^*"
}

run_build_cached() {
  set -- build --max-jobs 0 --no-link --print-out-paths --option flake-registry '' \
    --option always-allow-substitutes true
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    set -- "$@" --impure
  fi
  if [ "$ALLOW_FALLBACK" -eq 1 ]; then
    set -- "$@" --option fallback true --option connect-timeout 8 --option download-attempts 2
  fi
  set -- "$@" "$TARGET"
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    NIXPKGS_ALLOW_UNFREE=1 nix "$@"
  else
    nix "$@"
  fi
}

run_build_local() {
  set -- build --max-jobs 1 --no-link --print-out-paths --option flake-registry '' \
    --option always-allow-substitutes true
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    set -- "$@" --impure
  fi
  set -- "$@" "$TARGET"
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    NIXPKGS_ALLOW_UNFREE=1 nix "$@"
  else
    nix "$@"
  fi
}

run_build_restore_offline() {
  set -- build --max-jobs 0 --offline --no-link --print-out-paths --option flake-registry ''
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    set -- "$@" --impure
  fi
  set -- "$@" "$TARGET"
  if [ "$ALLOW_UNFREE" -eq 1 ]; then
    NIXPKGS_ALLOW_UNFREE=1 nix "$@"
  else
    nix "$@"
  fi
}

PROF=""
TARGET=""
STORE_PATHS=""
KEY=""
MODE=""
ALLOW_UNFREE=0
ALLOW_FALLBACK=0
HAS_PRIO=0
PRIO=""
REPLACE_KEY=""
EXISTING_PATH=""
DRVS=""

case "$OP" in
  install)
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --profile) [ "$#" -ge 2 ] || { echo 'missing --profile value' >&2; exit 2; }; PROF="$2"; shift 2 ;;
        --target) [ "$#" -ge 2 ] || { echo 'missing --target value' >&2; exit 2; }; TARGET="$2"; shift 2 ;;
        --mode) [ "$#" -ge 2 ] || { echo 'missing --mode value' >&2; exit 2; }; MODE="$2"; shift 2 ;;
        --unfree) ALLOW_UNFREE=1; shift ;;
        --fallback) ALLOW_FALLBACK=1; shift ;;
        --priority) [ "$#" -ge 2 ] || { echo 'missing --priority value' >&2; exit 2; }; HAS_PRIO=1; PRIO="$2"; shift 2 ;;
        --replace-key) [ "$#" -ge 2 ] || { echo 'missing --replace-key value' >&2; exit 2; }; REPLACE_KEY="$2"; shift 2 ;;
        --existing-path) [ "$#" -ge 2 ] || { echo 'missing --existing-path value' >&2; exit 2; }; EXISTING_PATH="$2"; shift 2 ;;
        *) echo "unknown install option: $1" >&2; exit 2 ;;
      esac
    done
    [ -n "$PROF" ] && [ -n "$TARGET" ] || { echo 'missing --profile or --target' >&2; exit 2; }
    case "$MODE" in
      cached|local) ;;
      *) echo "invalid --mode: $MODE" >&2; exit 2 ;;
    esac
    if [ "$MODE" = local ] && [ "$ALLOW_FALLBACK" -eq 1 ]; then
      echo 'refusing --fallback with --mode local (--max-jobs 1)' >&2
      exit 2
    fi
    if [ "$HAS_PRIO" -eq 1 ]; then
      validate_int "$PRIO" || { echo "invalid --priority: $PRIO" >&2; exit 2; }
    fi
    if [ -n "$EXISTING_PATH" ]; then
      validate_store_path "$EXISTING_PATH" || { echo "invalid --existing-path: $EXISTING_PATH" >&2; exit 2; }
    fi
    mkdir -p "$(dirname "$PROF")"
    case "$MODE" in
      cached)
        OUT=$(run_build_cached)
        ;;
      local)
        OUT=$(run_build_local)
        ;;
    esac
    set -- $OUT
    [ "$#" -ge 1 ] || { echo 'nix build returned no valid store path' >&2; exit 1; }
    PRIMARY="$1"
    for p in "$@"; do
      case "$p" in
        *-man|*-doc|*-dev|*-info|*-debug) ;;
        *) PRIMARY="$p"; break ;;
      esac
    done
    if [ -n "$REPLACE_KEY" ] && [ -n "$EXISTING_PATH" ]; then
      if [ "$PRIMARY" != "$EXISTING_PATH" ]; then
        safe_replace_install "$TARGET"
      fi
    else
      run_profile_install "$TARGET"
    fi
    for p in "$@"; do
      printf 'ORONIX_STORE_PATH=%s\n' "$p"
    done
    ;;

  restore-flake)
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --profile) [ "$#" -ge 2 ] || { echo 'missing --profile value' >&2; exit 2; }; PROF="$2"; shift 2 ;;
        --target) [ "$#" -ge 2 ] || { echo 'missing --target value' >&2; exit 2; }; TARGET="$2"; shift 2 ;;
        --unfree) ALLOW_UNFREE=1; shift ;;
        --priority) [ "$#" -ge 2 ] || { echo 'missing --priority value' >&2; exit 2; }; HAS_PRIO=1; PRIO="$2"; shift 2 ;;
        --replace-key) [ "$#" -ge 2 ] || { echo 'missing --replace-key value' >&2; exit 2; }; REPLACE_KEY="$2"; shift 2 ;;
        *) echo "unknown restore-flake option: $1" >&2; exit 2 ;;
      esac
    done
    [ -n "$PROF" ] && [ -n "$TARGET" ] || { echo 'missing --profile or --target' >&2; exit 2; }
    if [ "$HAS_PRIO" -eq 1 ]; then
      validate_int "$PRIO" || { echo "invalid --priority: $PRIO" >&2; exit 2; }
    fi
    mkdir -p "$(dirname "$PROF")"
    OUT=$(run_build_restore_offline)
    set -- $OUT
    [ "$#" -ge 1 ] || { echo 'nix build returned no valid store path' >&2; exit 1; }
    if [ -n "$REPLACE_KEY" ]; then
      safe_replace_install "$TARGET"
    else
      run_profile_install "$TARGET"
    fi
    for p in "$@"; do
      printf 'ORONIX_STORE_PATH=%s\n' "$p"
    done
    ;;

  install-store-path)
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --profile) [ "$#" -ge 2 ] || { echo 'missing --profile value' >&2; exit 2; }; PROF="$2"; shift 2 ;;
        --store-path) [ "$#" -ge 2 ] || { echo 'missing --store-path value' >&2; exit 2; }; STORE_PATHS="$STORE_PATHS $2"; shift 2 ;;
        --priority) [ "$#" -ge 2 ] || { echo 'missing --priority value' >&2; exit 2; }; HAS_PRIO=1; PRIO="$2"; shift 2 ;;
        --replace-key) [ "$#" -ge 2 ] || { echo 'missing --replace-key value' >&2; exit 2; }; REPLACE_KEY="$2"; shift 2 ;;
        --drv) [ "$#" -ge 2 ] || { echo 'missing --drv value' >&2; exit 2; }; DRVS="$DRVS $2"; shift 2 ;;
        *) echo "unknown install-store-path option: $1" >&2; exit 2 ;;
      esac
    done
    [ -n "$PROF" ] || { echo 'missing --profile' >&2; exit 2; }
    [ -n "$STORE_PATHS" ] || { echo 'missing --store-path' >&2; exit 2; }
    for p in $STORE_PATHS; do
      validate_store_path "$p" || { echo "invalid --store-path: $p" >&2; exit 2; }
    done
    for d in $DRVS; do
      validate_store_path "$d" || { echo "invalid --drv: $d" >&2; exit 2; }
    done
    if [ "$HAS_PRIO" -eq 1 ]; then
      validate_int "$PRIO" || { echo "invalid --priority: $PRIO" >&2; exit 2; }
    fi
    mkdir -p "$(dirname "$PROF")"
    for d in $DRVS; do
      build_drv_outputs "$d"
    done
    for p in $STORE_PATHS; do
      realise_substituted "$p"
    done
    # shellcheck disable=SC2086
    if [ -n "$REPLACE_KEY" ]; then
      safe_replace_install $STORE_PATHS
    else
      run_profile_install $STORE_PATHS
    fi
    for p in $STORE_PATHS; do
      printf 'ORONIX_STORE_PATH=%s\n' "$p"
    done
    ;;

  remove)
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --profile) [ "$#" -ge 2 ] || { echo 'missing --profile value' >&2; exit 2; }; PROF="$2"; shift 2 ;;
        --key) [ "$#" -ge 2 ] || { echo 'missing --key value' >&2; exit 2; }; KEY="$2"; shift 2 ;;
        *) echo "unknown remove option: $1" >&2; exit 2 ;;
      esac
    done
    [ -n "$PROF" ] && [ -n "$KEY" ] || { echo 'missing --profile or --key' >&2; exit 2; }
    exec nix profile remove --profile "$PROF" "$KEY"
    ;;

  *)
    echo "unknown nix-profile-op subcommand: $OP" >&2
    exit 2
    ;;
esac
