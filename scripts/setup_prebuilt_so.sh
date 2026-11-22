#!/usr/bin/env bash
# Setup Prebuilt Native Library for HisnGram / Puregram (Linux / macOS)
# Target: TMessagesProj/src/main/jniLibs/arm64-v8a/libtmessages.49.so

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
TARGET_DIR="$ROOT_DIR/TMessagesProj/src/main/jniLibs/arm64-v8a"
TARGET_FILE="$TARGET_DIR/libtmessages.49.so"
RELEASE_TAG="v13.1.1"
REMOTE_URL="https://github.com/dr-mohammed-hamed/puregram/releases/download/$RELEASE_TAG/libtmessages.49.so"

echo "=========================================================="
echo " HisnGram / Puregram Native Library Setup (arm64-v8a)"
echo "=========================================================="

if [ -f "$TARGET_FILE" ]; then
    FILE_SIZE=$(wc -c <"$TARGET_FILE" 2>/dev/null || stat -c%s "$TARGET_FILE" 2>/dev/null || echo 0)
    if [ "$FILE_SIZE" -gt 10000000 ]; then
        echo " [OK] Prebuilt native library already exists: $TARGET_FILE ($((FILE_SIZE / 1024 / 1024)) MB)"
        exit 0
    fi
fi

mkdir -p "$TARGET_DIR"

# Step 1: Check if an APK exists locally in repository root to extract from
for APK in "$ROOT_DIR"/*.apk; do
    if [ -f "$APK" ]; then
        echo " Attempting extraction from local APK: $(basename "$APK")..."
        if unzip -p "$APK" "lib/arm64-v8a/libtmessages.49.so" > "$TARGET_FILE" 2>/dev/null; then
            EXTRACTED_SIZE=$(wc -c <"$TARGET_FILE" 2>/dev/null || stat -c%s "$TARGET_FILE" 2>/dev/null || echo 0)
            if [ "$EXTRACTED_SIZE" -gt 10000000 ]; then
                echo " [SUCCESS] Extracted libtmessages.49.so from local APK ($((EXTRACTED_SIZE / 1024 / 1024)) MB)!"
                exit 0
            fi
        fi
        rm -f "$TARGET_FILE"
    fi
done

# Step 2: Download from GitHub Releases
echo " Downloading prebuilt libtmessages.49.so from GitHub Releases..."
echo " URL: $REMOTE_URL"

if command -v curl >/dev/null 2>&1; then
    curl -L --fail "$REMOTE_URL" -o "$TARGET_FILE" || rm -f "$TARGET_FILE"
elif command -v wget >/dev/null 2>&1; then
    wget -O "$TARGET_FILE" "$REMOTE_URL" || rm -f "$TARGET_FILE"
else
    echo " [ERROR] Neither curl nor wget found."
    exit 1
fi

if [ -f "$TARGET_FILE" ]; then
    DOWNLOADED_SIZE=$(wc -c <"$TARGET_FILE" 2>/dev/null || stat -c%s "$TARGET_FILE" 2>/dev/null || echo 0)
    if [ "$DOWNLOADED_SIZE" -gt 10000000 ]; then
        echo " [SUCCESS] Downloaded libtmessages.49.so ($((DOWNLOADED_SIZE / 1024 / 1024)) MB) successfully!"
        exit 0
    fi
    rm -f "$TARGET_FILE"
fi

echo " [ERROR] Failed to download automatically."
echo ""
echo " Manual Alternative:"
echo "  1. Download libtmessages.49.so from the GitHub Releases page ($RELEASE_TAG)."
echo "  2. Place it in: TMessagesProj/src/main/jniLibs/arm64-v8a/libtmessages.49.so"
echo "  3. Or set 'puregram.usePrebuiltSo=false' in gradle.properties to build from C++ source via NDK."
exit 1
