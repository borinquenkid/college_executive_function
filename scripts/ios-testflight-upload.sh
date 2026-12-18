#!/bin/bash
#
# Archives the iOS app on this Mac and uploads it to App Store Connect (TestFlight).
# Fallback for when Xcode Cloud isn't building release tags. Nothing reaches the App Store until
# someone submits the uploaded build for review in App Store Connect.
#
# Usage: scripts/ios-testflight-upload.sh [build-number] ["What's New text"]
#   Without a build number it asks App Store Connect for the next free one: one more than the
#   highest used by any upload or Xcode Cloud run, so the two never collide.
#   With What's New text, it then waits for Apple to process the build and submits it for App
#   Review (scripts/ios-submit-for-review.py; needs the App Store Connect API key). Once
#   approved, it goes live at once, like Android on the Play Store.
#
# Needs: the repo-root .env (Google client IDs and OTLP secrets — Release builds refuse to run
# without the telemetry ones), SDKMAN's JDK, and Xcode signed in to the Borinquen Terrier LLC team.

set -euo pipefail

# An all-digit first argument is the build number; anything else is the release notes.
if [[ "${1:-}" =~ ^[0-9]+$ ]]; then
    BUILD_NUMBER="$1"; WHATS_NEW="${2:-}"
else
    BUILD_NUMBER=""; WHATS_NEW="${1:-}"
fi
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

XCCONFIG=iosApp/Configuration/Config.xcconfig
VERSION=$(sed -n 's/^MARKETING_VERSION=//p' "$XCCONFIG")
TEAM_ID=$(sed -n 's/^TEAM_ID=//p' "$XCCONFIG")
TAG="v$VERSION"

# Ship exactly the tagged release. Xcode rewrites its Xcode Cloud manifest on its own, which
# isn't part of the app, so that one folder is allowed to differ.
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null || { echo "No tag $TAG for MARKETING_VERSION=$VERSION" >&2; exit 1; }
changed=$(git diff --name-only "$TAG" -- . ':!iosApp/iosApp.xcodeproj/xcshareddata/xcodecloud')
if [ -n "$changed" ]; then
    echo "Working tree differs from $TAG; refusing to upload:" >&2
    echo "$changed" >&2
    exit 1
fi

if [ -z "$BUILD_NUMBER" ]; then
    BUILD_NUMBER=$(python3 "$ROOT/scripts/ios-submit-for-review.py" --next-build) || {
        echo "Couldn't get the next build number from App Store Connect; pass one explicitly." >&2
        exit 1
    }
    echo "Next free build number: $BUILD_NUMBER"
fi

# Xcode's IPA packaging shells out to whichever `rsync` is first on PATH, and Homebrew's rsync
# breaks it ("Copy failed" / upload hangs at "Waiting for App Store Connect analysis response").
# Point `rsync` at macOS's own /usr/bin/rsync for this run only.
RSYNC_SHIM=$(mktemp -d)
trap 'rm -rf "$RSYNC_SHIM"' EXIT
ln -s /usr/bin/rsync "$RSYNC_SHIM/rsync"
export PATH="$RSYNC_SHIM:$PATH"
echo "Using rsync: $(command -v rsync)"

OUT="$ROOT/build/ios-release/$VERSION-$BUILD_NUMBER"
ARCHIVE="$OUT/CEF.xcarchive"
mkdir -p "$OUT"

cat > "$OUT/exportOptions.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>method</key><string>app-store-connect</string>
    <key>destination</key><string>upload</string>
    <key>teamID</key><string>$TEAM_ID</string>
    <key>signingStyle</key><string>automatic</string>
    <key>manageAppVersionAndBuildNumber</key><false/>
    <key>uploadSymbols</key><true/>
</dict>
</plist>
PLIST

echo "Archiving $VERSION ($BUILD_NUMBER) from $TAG..."
# A generic destination: archiving against a connected iPhone hung in CoreDevice discovery.
xcodebuild archive \
    -project iosApp/iosApp.xcodeproj \
    -scheme iosApp \
    -configuration Release \
    -destination 'generic/platform=iOS' \
    -archivePath "$ARCHIVE" \
    -allowProvisioningUpdates \
    CURRENT_PROJECT_VERSION="$BUILD_NUMBER"

echo "Uploading to App Store Connect..."
xcodebuild -exportArchive \
    -archivePath "$ARCHIVE" \
    -exportOptionsPlist "$OUT/exportOptions.plist" \
    -exportPath "$OUT/export" \
    -allowProvisioningUpdates

echo "Uploaded $VERSION ($BUILD_NUMBER). It appears in TestFlight once Apple finishes processing it."

if [ -n "$WHATS_NEW" ]; then
    python3 "$ROOT/scripts/ios-submit-for-review.py" --version "$VERSION" --build "$BUILD_NUMBER" --whats-new "$WHATS_NEW"
else
    echo "Not submitted for App Review. To submit:"
    echo "  scripts/ios-submit-for-review.py --build $BUILD_NUMBER --whats-new \"...\""
fi
