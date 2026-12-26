#!/usr/bin/env bash
set -euo pipefail

ADB="${ADB:-adb}"
SERIAL="${1:-}"
PKG="com.waimaihub.app"
COMP="${PKG}/com.waimaihub.app.companion.WaimaiCompanionService"

adb_cmd() {
  if [ -n "$SERIAL" ]; then
    "$ADB" -s "$SERIAL" "$@"
  else
    "$ADB" "$@"
  fi
}

echo "[1/3] Checking connected ADB device..."
adb_cmd get-state >/dev/null

echo "[2/3] Granting WRITE_SECURE_SETTINGS to ${PKG}..."
adb_cmd shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS

echo "[3/3] Enabling WaimaiCompanionService (preserving existing accessibility services)..."
CUR="$(adb_cmd shell settings get secure enabled_accessibility_services | tr -d '\r\n')"
if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then
  NEXT="$COMP"
else
  case ":$CUR:" in
    *":$COMP:"*) NEXT="$CUR" ;;
    *) NEXT="${CUR}:${COMP}" ;;
  esac
fi
adb_cmd shell settings put secure enabled_accessibility_services "'$NEXT'"
adb_cmd shell settings put secure accessibility_enabled 1

echo "Done! WaimaiHub WRITE_SECURE_SETTINGS and companion service are now active."
