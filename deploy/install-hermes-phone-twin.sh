#!/usr/bin/env bash
# Safe, idempotent installer for Hermes Phone Twin cloud plugin.
# Stages cloud/hermes-phone-twin/ (excluding tests and caches), validates BEFORE touching the live
# installation, swaps into $HERMES_HOME/plugins/phone-twin with timestamped backup, runs
# `hermes plugins enable phone-twin`, and automatically restores the backup if enable fails.
#
# PRODUCTION GUARDRAIL:
#   NEVER restart or modify your live production AI gateway service during plugin installation!
#   Only reload/restart hermes-agent if a process restart is required after enabling the plugin.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SRC_DIR="${REPO_ROOT}/cloud/hermes-phone-twin"
HERMES_HOME_DIR="${HERMES_HOME:-${HOME}/.hermes}"
DRY_RUN=0
SKIP_ENABLE=0

usage() {
  cat <<'EOF'
Usage: install-hermes-phone-twin.sh [options]

Options:
  --hermes-home <dir>   Target HERMES_HOME directory (default: $HERMES_HOME or ~/.hermes)
  --dry-run             Show planned actions without modifying files or running hermes CLI
  --skip-enable         Install files only; do not invoke `hermes plugins enable phone-twin`
  -h, --help            Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --hermes-home)
      HERMES_HOME_DIR="${2:?missing --hermes-home value}"
      shift 2
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    --skip-enable)
      SKIP_ENABLE=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [[ ! -f "${SRC_DIR}/plugin.yaml" ]]; then
  echo "ERROR: plugin source not found at ${SRC_DIR}/plugin.yaml" >&2
  exit 1
fi

PLUGINS_DIR="${HERMES_HOME_DIR}/plugins"
TARGET_DIR="${PLUGINS_DIR}/phone-twin"
BACKUP_ROOT="${HERMES_HOME_DIR}/backups/phone-twin"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"

echo "[phone-twin] Source:      ${SRC_DIR}"
echo "[phone-twin] Destination: ${TARGET_DIR}"

if [[ "${DRY_RUN}" -eq 1 ]]; then
  echo "[phone-twin] DRY RUN: would copy plugin files (excluding tests/, pytest.ini, caches) to a staging dir"
  echo "[phone-twin] DRY RUN: would run 'hermes plugins validate <stage_dir>' BEFORE modifying ${TARGET_DIR}"
  echo "[phone-twin] DRY RUN: would back up existing ${TARGET_DIR} (if present) to ${BACKUP_ROOT}/${STAMP}"
  echo "[phone-twin] DRY RUN: would swap staged plugin into ${TARGET_DIR} matching ${PLUGINS_DIR} permissions"
  if [[ "${SKIP_ENABLE}" -eq 0 ]]; then
    echo "[phone-twin] DRY RUN: would run 'hermes plugins enable phone-twin' (auto-restoring backup on failure)"
  fi
  echo "[phone-twin] REMINDER: Do NOT restart magpie.service."
  exit 0
fi

mkdir -p "${PLUGINS_DIR}"

STAGE_DIR="$(mktemp -d "${PLUGINS_DIR}/.phone-twin-stage.XXXXXX")"
BACKUP_DIR=""
cleanup() {
  if [[ -n "${STAGE_DIR:-}" && ( -e "${STAGE_DIR}" || -L "${STAGE_DIR}" ) ]]; then
    rm -rf "${STAGE_DIR}"
  fi
}
trap cleanup EXIT

# Copy clean production plugin files (excluding caches, tests/, and pytest.ini).
if command -v rsync >/dev/null 2>&1; then
  rsync -a \
    --exclude '__pycache__/' \
    --exclude '.pytest_cache/' \
    --exclude 'tests/' \
    --exclude 'pytest.ini' \
    --exclude '*.pyc' \
    --exclude '*.pyo' \
    "${SRC_DIR}/" "${STAGE_DIR}/"
else
  cp -a "${SRC_DIR}/." "${STAGE_DIR}/"
  rm -rf "${STAGE_DIR}/tests" "${STAGE_DIR}/pytest.ini"
  find "${STAGE_DIR}" \( -name '__pycache__' -o -name '.pytest_cache' \) -type d -exec rm -rf {} + 2>/dev/null || true
  find "${STAGE_DIR}" \( -name '*.pyc' -o -name '*.pyo' \) -type f -delete 2>/dev/null || true
fi

# Match ${PLUGINS_DIR} permissions rather than hardcoding 700.
if ! chmod --reference="${PLUGINS_DIR}" "${STAGE_DIR}" 2>/dev/null; then
  PLUGINS_MODE="$(stat -c '%a' "${PLUGINS_DIR}" 2>/dev/null || stat -f '%Lp' "${PLUGINS_DIR}" 2>/dev/null || true)"
  if [[ -n "${PLUGINS_MODE}" ]]; then
    chmod "${PLUGINS_MODE}" "${STAGE_DIR}" || true
  fi
fi

# Validate staged plugin BEFORE moving or replacing the live installation.
if command -v hermes >/dev/null 2>&1; then
  echo "[phone-twin] Validating staged plugin..."
  HERMES_HOME="${HERMES_HOME_DIR}" hermes plugins validate "${STAGE_DIR}"
else
  echo "[phone-twin] WARNING: 'hermes' CLI not found on PATH; skipping pre-swap validation." >&2
fi

if [[ -e "${TARGET_DIR}" || -L "${TARGET_DIR}" ]]; then
  mkdir -p "${BACKUP_ROOT}"
  BACKUP_DIR="${BACKUP_ROOT}/${STAMP}"
  if [[ -e "${BACKUP_DIR}" || -L "${BACKUP_DIR}" ]]; then
    BACKUP_DIR="${BACKUP_ROOT}/${STAMP}-$$"
  fi
  echo "[phone-twin] Backing up previous installation to ${BACKUP_DIR}"
  mv "${TARGET_DIR}" "${BACKUP_DIR}"
fi

restore_backup() {
  echo "[phone-twin] ERROR: enabling plugin failed; rolling back ${TARGET_DIR}..." >&2
  rm -rf "${TARGET_DIR}"
  if [[ -n "${BACKUP_DIR}" && ( -e "${BACKUP_DIR}" || -L "${BACKUP_DIR}" ) ]]; then
    mv "${BACKUP_DIR}" "${TARGET_DIR}"
    echo "[phone-twin] Restored previous installation from ${BACKUP_DIR}" >&2
  fi
}

mv "${STAGE_DIR}" "${TARGET_DIR}"
echo "[phone-twin] Installed files into ${TARGET_DIR}"

if [[ "${SKIP_ENABLE}" -eq 0 ]]; then
  if command -v hermes >/dev/null 2>&1; then
    echo "[phone-twin] Enabling plugin phone-twin..."
    if ! HERMES_HOME="${HERMES_HOME_DIR}" hermes plugins enable phone-twin; then
      restore_backup
      exit 1
    fi
  else
    echo "[phone-twin] WARNING: 'hermes' CLI not found on PATH; run 'hermes plugins enable phone-twin' manually." >&2
  fi
fi

echo "[phone-twin] Done."
echo "[phone-twin] REMINDER: Never restart magpie.service. Restart only hermes-agent if needed."
