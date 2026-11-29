#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SOURCE_APK="${1:-$ROOT/android/app/build/outputs/apk/homemusic/debug/app-homemusic-debug.apk}"
APK_DIR="$ROOT/.local/music/.apk"
ARTIFACTS_DIR="$APK_DIR/artifacts"

if [ ! -f "$SOURCE_APK" ]; then
  echo "[NoMute APK] Не найден APK: $SOURCE_APK" >&2
  echo "Соберите сначала: (cd android && ./gradlew assembleHomemusicDebug)" >&2
  exit 1
fi

mkdir -p "$ARTIFACTS_DIR" "$ROOT/releases"

VER_NAME="${HM_VERSION_NAME:-1.0.0}"
VER_CODE="${HM_VERSION_CODE:-1}"
FILE_NAME="HomeMusic-${VER_NAME}-${VER_CODE}.apk"
SHA256=$(sha256sum "$SOURCE_APK" | awk '{print $1}')
SIZE=$(stat -c %s "$SOURCE_APK")
ARTIFACT_NAME="apk-${SHA256}.apk"

cp -f "$SOURCE_APK" "$APK_DIR/$FILE_NAME"
cp -f "$SOURCE_APK" "$ARTIFACTS_DIR/$ARTIFACT_NAME"
cp -f "$SOURCE_APK" "$ROOT/releases/NoMute-latest.apk"
cp -f "$SOURCE_APK" "$ROOT/releases/$FILE_NAME"

python3 - "$APK_DIR/latest.json" "$VER_NAME" "$VER_CODE" "$FILE_NAME" "$ARTIFACT_NAME" "$SHA256" "$SIZE" <<'PY'
import json, sys
out_path, ver_name, ver_code, file_name, art_name, sha256, size = sys.argv[1:]
manifest = {
    "version": ver_name,
    "versionCode": int(ver_code),
    "file": file_name,
    "sha256": sha256,
    "size": int(size),
    "full": {
        "url": f"/app/artifacts/{art_name}",
        "size": int(size),
        "sha256": sha256,
    },
    "patches": [],
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
PY

echo "[NoMute APK] Опубликовано: $APK_DIR/$FILE_NAME (${SIZE} байт, sha256=${SHA256:0:12}...)"
