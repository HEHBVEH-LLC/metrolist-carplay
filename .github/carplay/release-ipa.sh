#!/usr/bin/env bash
# Builds an unsigned IPA of the pushed carplay branch on this Mac and publishes it as a release of this fork.
# The sync workflow normally does this on a Blacksmith runner; this is the fallback.
#
#   .github/carplay/release-ipa.sh            build the latest Metrolist release, if not published yet
#   .github/carplay/release-ipa.sh --force    build and publish again, with a timestamped tag
#   .github/carplay/release-ipa.sh --release  use the Release configuration (needs well over 8 GB of RAM)
#
# Linking the Release framework runs out of memory on an 8 GB Mac and on GitHub's free Apple Silicon runner,
# and GitHub's Intel runner was still linking when it hit the job time limit. So builds default to Debug.
set -euo pipefail

force=false
configuration=Debug
for arg in "$@"; do
  case "$arg" in
    --force) force=true ;;
    --release) configuration=Release ;;
    *) echo "Usage: $0 [--force] [--release]" >&2; exit 1 ;;
  esac
done

repo=HEHBVEH-LLC/metrolist-carplay
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$root"

# Publish exactly what is on GitHub.
git fetch -q origin carplay
if [ "$(git rev-parse HEAD)" != "$(git rev-parse origin/carplay)" ]; then
  echo "Check out origin/carplay first (git switch carplay && git pull)." >&2
  exit 1
fi
if ! git diff --quiet HEAD; then
  echo "Commit or stash your changes first." >&2
  exit 1
fi
commit=$(git rev-parse HEAD)

upstream=$(gh release view --repo MetrolistGroup/Metrolist --json tagName --jq .tagName)
release="${upstream}-carplay"
if gh release view "$release" --repo "$repo" > /dev/null 2>&1; then
  if [ "$force" != true ]; then
    echo "$release is already published. Pass --force to publish another build."
    exit 0
  fi
  release="${release}.$(date -u +%Y%m%d%H%M)"
fi
echo "Building $release ($configuration) from ${commit:0:9}"

work="$HOME/Library/Caches/metrolist-carplay-ipa"
mkdir -p "$work"

# Give the compiler most of the RAM; one worker keeps a single compiler heap.
export GRADLE_OPTS='-Dorg.gradle.jvmargs="-XX:MaxRAMPercentage=90.0 -XX:+UseParallelGC"'
./gradlew --stop > /dev/null
trap './gradlew --stop > /dev/null' EXIT
framework_task="link${configuration}FrameworkIosArm64"
CONFIGURATION=$configuration ./gradlew ":shared:$framework_task" --max-workers=1 --no-configuration-cache

xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration "$configuration" \
  -destination 'generic/platform=iOS' -derivedDataPath "$work/DerivedData" \
  CODE_SIGNING_ALLOWED=NO ENABLE_DEBUG_DYLIB=NO build

# Sign ad hoc with the entitlements, so the signing tool knows which capabilities to request.
group=$(sed -n 's/^METROLIST_APP_GROUP_ID = //p' iosApp/Configuration/Config.xcconfig)
rm -rf "$work/Payload" "$work"/*.ipa "$work"/*.entitlements
sed "s/\$(METROLIST_APP_GROUP_ID)/$group/" iosApp/Configuration/iosApp.entitlements > "$work/app.entitlements"
sed "s/\$(METROLIST_APP_GROUP_ID)/$group/" iosApp/MetrolistWidget/MetrolistWidget.entitlements > "$work/widget.entitlements"
mkdir "$work/Payload"
cp -R "$work/DerivedData/Build/Products/$configuration-iphoneos/Metrolist.app" "$work/Payload/"
app="$work/Payload/Metrolist.app"
for framework in "$app"/Frameworks/*; do codesign --force --sign - "$framework"; done
codesign --force --sign - --entitlements "$work/widget.entitlements" "$app/PlugIns/MetrolistWidget.appex"
codesign --force --sign - --entitlements "$work/app.entitlements" "$app"
ipa="$work/Metrolist-CarPlay-${upstream}.ipa"
(cd "$work" && zip -qry "$ipa" Payload)

gh release create "$release" "$ipa" --repo "$repo" --target "$commit" --title "$release" \
  --notes "Metrolist ${upstream} with the CarPlay audio engine ($configuration build). Sign and install the IPA with Sideloadly."
echo "Published https://github.com/$repo/releases/tag/$release"
