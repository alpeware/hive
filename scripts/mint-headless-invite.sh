#!/usr/bin/env bash
set -euo pipefail

# HIVE-BIP-004 (ops, non-W3) — Headless Single-Use Faucet INVITE.json Minter
# Produces:
#   1. A 0400 read-only container mount file (<out-dir>/<harness>-INVITE.json)
#      following schema `bitecho.invite/v1` (NEVER leaked to stdout by default).
#   2. The canonical hashed EDN entry for `/etc/bitecho-faucet/config.edn`
#      (zero plaintext secret).
#   3. The exact hardened Docker `-v <host>:/run/secrets/INVITE.json:ro` flag.

usage() {
  cat <<'EOF'
Usage: ./scripts/mint-headless-invite.sh --out-dir <dir> [options]

Options:
  --out-dir <dir>            Required output directory for 0400 <harness>-INVITE.json
  --harness <name>           Harness label (default: generic; alphanumeric/dash/underscore)
  --code <plaintext>         Use an explicit invite code instead of generating one
  --prefix <prefix>          Prefix for generated invite code (default: bitecho-pilot)
  --faucet-url <url>         Faucet base URL (default: https://faucet.ingress.bitecho.org)
  --subnet-id <subnet>       Welcome subnet ID (default: bitecho.org/welcome-01)
  --expires-epoch <int>      Optional expiry epoch for the invite
  --max-cap-ech <int>        Optional per-invite Spend-DAC cap override (uECH)
  --max-per-epoch-bps <int>  Optional per-invite rate limit override (bps)
  -h, --help                 Show this help
EOF
}

OUT_DIR=""
HARNESS="generic"
CODE=""
PREFIX="bitecho-pilot"
FAUCET_URL="https://faucet.ingress.bitecho.org"
SUBNET_ID="bitecho.org/welcome-01"
EXPIRES_EPOCH=""
MAX_CAP_ECH=""
MAX_PER_EPOCH_BPS=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out-dir)
      [[ $# -ge 2 ]] || { echo "ERROR: --out-dir requires an argument" >&2; exit 2; }
      OUT_DIR="$2"; shift 2 ;;
    --harness)
      [[ $# -ge 2 ]] || { echo "ERROR: --harness requires an argument" >&2; exit 2; }
      HARNESS="$2"; shift 2 ;;
    --code)
      [[ $# -ge 2 ]] || { echo "ERROR: --code requires an argument" >&2; exit 2; }
      CODE="$2"; shift 2 ;;
    --prefix)
      [[ $# -ge 2 ]] || { echo "ERROR: --prefix requires an argument" >&2; exit 2; }
      PREFIX="$2"; shift 2 ;;
    --faucet-url)
      [[ $# -ge 2 ]] || { echo "ERROR: --faucet-url requires an argument" >&2; exit 2; }
      FAUCET_URL="$2"; shift 2 ;;
    --subnet-id)
      [[ $# -ge 2 ]] || { echo "ERROR: --subnet-id requires an argument" >&2; exit 2; }
      SUBNET_ID="$2"; shift 2 ;;
    --expires-epoch)
      [[ $# -ge 2 ]] || { echo "ERROR: --expires-epoch requires an argument" >&2; exit 2; }
      EXPIRES_EPOCH="$2"; shift 2 ;;
    --max-cap-ech)
      [[ $# -ge 2 ]] || { echo "ERROR: --max-cap-ech requires an argument" >&2; exit 2; }
      MAX_CAP_ECH="$2"; shift 2 ;;
    --max-per-epoch-bps)
      [[ $# -ge 2 ]] || { echo "ERROR: --max-per-epoch-bps requires an argument" >&2; exit 2; }
      MAX_PER_EPOCH_BPS="$2"; shift 2 ;;
    -h|--help)
      usage; exit 0 ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      usage >&2
      exit 2 ;;
  esac
done

# Loud precondition checks (AGENTS.md Rule 6)
[[ -n "$OUT_DIR" ]] || { echo "ERROR: --out-dir is required" >&2; usage >&2; exit 2; }
[[ "$HARNESS" =~ ^[a-zA-Z0-9_-]+$ ]] || { echo "ERROR: invalid --harness label: $HARNESS" >&2; exit 2; }
command -v clojure >/dev/null 2>&1 || { echo "ERROR: 'clojure' CLI not found in PATH" >&2; exit 1; }
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
[[ -f "${REPO_ROOT}/deps.edn" ]] || { echo "ERROR: deps.edn not found in ${REPO_ROOT}" >&2; exit 1; }

if [[ -z "$CODE" ]]; then
  if command -v openssl >/dev/null 2>&1; then
    RAND_HEX="$(openssl rand -hex 8)"
  elif command -v python3 >/dev/null 2>&1; then
    RAND_HEX="$(python3 -c 'import secrets; print(secrets.token_hex(8))')"
  else
    echo "ERROR: neither openssl nor python3 available to generate random invite suffix" >&2
    exit 1
  fi
  CODE="${PREFIX}-${HARNESS}-${RAND_HEX}"
fi

[[ -n "${CODE// }" ]] || { echo "ERROR: invite code must not be blank" >&2; exit 2; }

for num_pair in "expires-epoch:${EXPIRES_EPOCH}" "max-cap-ech:${MAX_CAP_ECH}" "max-per-epoch-bps:${MAX_PER_EPOCH_BPS}"; do
  k="${num_pair%%:*}"
  v="${num_pair#*:}"
  if [[ -n "$v" && ! "$v" =~ ^[0-9]+$ ]]; then
    echo "ERROR: --${k} must be a non-negative integer, got: ${v}" >&2
    exit 2
  fi
done

umask 077
mkdir -p "$OUT_DIR"
chmod 700 "$OUT_DIR"
ABS_OUT_DIR="$(cd "$OUT_DIR" && pwd)"
TARGET_FILE="${ABS_OUT_DIR}/${HARNESS}-INVITE.json"
TMP_FILE="${TARGET_FILE}.tmp.$$"

cleanup() {
  rm -f "$TMP_FILE" 2>/dev/null || true
}
trap cleanup EXIT

cd "${REPO_ROOT}"

BITECHO_INVITE_CODE="$CODE" \
BITECHO_INVITE_HARNESS="$HARNESS" \
BITECHO_INVITE_FAUCET_URL="$FAUCET_URL" \
BITECHO_INVITE_SUBNET="$SUBNET_ID" \
BITECHO_INVITE_EXPIRES="$EXPIRES_EPOCH" \
BITECHO_INVITE_CAP="$MAX_CAP_ECH" \
BITECHO_INVITE_BPS="$MAX_PER_EPOCH_BPS" \
BITECHO_INVITE_TMP="$TMP_FILE" \
BITECHO_INVITE_TARGET="$TARGET_FILE" \
clojure -M -e '
(require (quote [bitecho.hive.headless-invite :as hi])
         (quote [clojure.data.json :as json]))
(let [env (fn [k] (System/getenv k))
      parse-opt (fn [k] (let [s (env k)] (when (and s (pos? (count s))) (Long/parseLong s))))
      opts (cond-> {:invite-code (env "BITECHO_INVITE_CODE")
                    :harness (env "BITECHO_INVITE_HARNESS")
                    :faucet-url (env "BITECHO_INVITE_FAUCET_URL")
                    :subnet-id (env "BITECHO_INVITE_SUBNET")
                    :issued-at-ms (System/currentTimeMillis)}
             (parse-opt "BITECHO_INVITE_EXPIRES") (assoc :expires-epoch (parse-opt "BITECHO_INVITE_EXPIRES"))
             (parse-opt "BITECHO_INVITE_CAP") (assoc :max-cap-ech (parse-opt "BITECHO_INVITE_CAP"))
             (parse-opt "BITECHO_INVITE_BPS") (assoc :max-per-epoch-bps (parse-opt "BITECHO_INVITE_BPS")))
      art (hi/build-invite-artifact opts)
      mount-spec (hi/build-docker-mount-spec (env "BITECHO_INVITE_TARGET"))]
  (when-not (and (:ok? art) (:ok? mount-spec))
    (binding [*out* *err*]
      (println "ERROR: headless invite build failed:" (pr-str {:art art :mount mount-spec})))
    (System/exit 1))
  (spit (env "BITECHO_INVITE_TMP") (str (json/write-str (:container-invite-json art)) "\n"))
  (let [[h rec] (:faucet-config-entry art)]
    (println "=== Headless Invite Minted (Plaintext written ONLY to 0400 file) ===")
    (println (str "INVITE_HASH:   " h))
    (println (str "INVITE_FILE:   " (env "BITECHO_INVITE_TARGET") " (mode 0400)"))
    (println (str "DOCKER_MOUNT:  -v " (:mount-flag mount-spec)))
    (println "FAUCET_CONFIG_EDN_ENTRY (paste inside [:faucet :invites] in /etc/bitecho-faucet/config.edn):")
    (println (str "  " (pr-str h) " " (pr-str rec)))))
'

chmod 400 "$TMP_FILE"
mv -f "$TMP_FILE" "$TARGET_FILE"
trap - EXIT
