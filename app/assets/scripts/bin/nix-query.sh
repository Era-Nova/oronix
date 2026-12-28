#!/bin/sh
set -eu
set -f

export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt

if [ "$#" -lt 1 ]; then
  echo 'Usage: nix-query.sh <prefetch-tarball|prefetch-store-paths|flake-metadata|flake-search|flake-templates|dry-run> [args...]' >&2
  exit 2
fi

OP="$1"
shift

case "$OP" in
  prefetch-tarball)
    if [ "$#" -ne 2 ] || [ -z "$1" ] || [ -z "$2" ]; then
      echo 'Usage: nix-query.sh prefetch-tarball <name> <url>' >&2
      exit 2
    fi
    case "$1" in
      */*) echo "invalid prefetch name: $1" >&2; exit 2 ;;
    esac
    exec nix store prefetch-file --unpack --json --name "$1" "$2"
    ;;

  prefetch-store-paths)
    if [ "$#" -lt 2 ]; then
      echo 'Usage: nix-query.sh prefetch-store-paths <substituters_or_empty> <store_path...>' >&2
      exit 2
    fi
    SUBS="$1"
    shift
    rc=0
    if [ -n "$SUBS" ]; then
      nix-store -r --ignore-unknown --option max-jobs 0 --option fallback true \
        --option connect-timeout 3 --option download-attempts 1 \
        --option substituters "$SUBS" --option extra-substituters '' "$@" >/dev/null || rc=$?
    else
      nix-store -r --ignore-unknown --option max-jobs 0 --option fallback true \
        --option connect-timeout 3 --option download-attempts 1 "$@" >/dev/null || rc=$?
    fi
    if [ "$rc" -eq 137 ]; then
      exit 137
    fi
    exit 0
    ;;

  flake-metadata)
    if [ "$#" -ne 5 ]; then
      echo 'Usage: nix-query.sh flake-metadata <refresh|offline> <no_write_lock:0|1> <connect_timeout> <stalled_timeout> <flake_url>' >&2
      exit 2
    fi
    MODE="$1"
    NO_LOCK="$2"
    CT="$3"
    ST="$4"
    FLAKE_URL="$5"
    case "$NO_LOCK" in
      0|1) ;;
      *) echo "invalid no_write_lock: $NO_LOCK" >&2; exit 2 ;;
    esac
    [ -n "$FLAKE_URL" ] || { echo 'empty flake_url' >&2; exit 2; }
    case "$MODE" in
      refresh)
        case "$CT" in ''|*[!0-9]*) echo "invalid connect_timeout: $CT" >&2; exit 2 ;; esac
        case "$ST" in ''|*[!0-9]*) echo "invalid stalled_timeout: $ST" >&2; exit 2 ;; esac
        set -- flake metadata --refresh --json
        if [ "$NO_LOCK" = 1 ]; then
          set -- "$@" --no-write-lock-file
        fi
        set -- "$@" --option flake-registry '' \
          --option connect-timeout "$CT" \
          --option stalled-download-timeout "$ST" \
          "$FLAKE_URL"
        exec nix "$@"
        ;;
      offline)
        set -- flake metadata --offline --json
        if [ "$NO_LOCK" = 1 ]; then
          set -- "$@" --no-write-lock-file
        fi
        set -- "$@" --option flake-registry '' "$FLAKE_URL"
        exec nix "$@"
        ;;
      *)
        echo "invalid flake-metadata mode: $MODE" >&2
        exit 2
        ;;
    esac
    ;;

  flake-search)
    if [ "$#" -ne 2 ] || [ -z "$1" ] || [ -z "$2" ]; then
      echo 'Usage: nix-query.sh flake-search <flake_ref> <guest_out_path>' >&2
      exit 2
    fi
    export NIXPKGS_ALLOW_UNFREE=1
    exec nix search --json --no-write-lock-file --option flake-registry '' "$1" '^' > "$2"
    ;;

  flake-templates)
    if [ "$#" -ne 3 ] || [ -z "$1" ] || [ -z "$2" ] || [ -z "$3" ]; then
      echo 'Usage: nix-query.sh flake-templates <flake_ref> <system> <guest_out_path>' >&2
      exit 2
    fi
    export ORONIX_FLAKE_REF="$1" ORONIX_SYSTEM="$2"
    exec nix eval --json --impure --no-write-lock-file --option flake-registry '' --expr \
      '(builtins.getFlake (builtins.getEnv "ORONIX_FLAKE_REF")).oronixTemplates.${builtins.getEnv "ORONIX_SYSTEM"} or { }' > "$3"
    ;;

  dry-run)
    if [ "$#" -ne 3 ] || [ -z "$3" ]; then
      echo 'Usage: nix-query.sh dry-run <allow_unfree:0|1> <substituters_or_empty> <target>' >&2
      exit 2
    fi
    ALLOW_UNFREE="$1"
    SUBS="$2"
    TARGET="$3"
    case "$ALLOW_UNFREE" in
      0|1) ;;
      *) echo "invalid allow_unfree: $ALLOW_UNFREE" >&2; exit 2 ;;
    esac
    set -- build --dry-run --no-link --option flake-registry '' \
      --option always-allow-substitutes true \
      --option fallback true
    if [ -n "$SUBS" ]; then
      set -- "$@" --option connect-timeout 5 --option download-attempts 1
    else
      set -- "$@" --option connect-timeout 8 --option download-attempts 2
    fi
    if [ "$ALLOW_UNFREE" = 1 ]; then
      set -- "$@" --impure
    fi
    if [ -n "$SUBS" ]; then
      set -- "$@" --option substituters "$SUBS" --option extra-substituters ''
    fi
    set -- "$@" "$TARGET"
    if [ "$ALLOW_UNFREE" = 1 ]; then
      export NIXPKGS_ALLOW_UNFREE=1
    fi
    exec nix "$@"
    ;;

  *)
    echo "unknown nix-query subcommand: $OP" >&2
    exit 2
    ;;
esac
