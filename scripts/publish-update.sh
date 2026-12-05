#!/usr/bin/env bash
# Publishes a GitHub release's APK to the update service on the log worker, which 0.4.0 checks.
# Later versions update from GitHub releases directly.
#   scripts/publish-update.sh v0.4.0
# Needs gh, and publishToken in ~/.android/zsync-release.properties (or PUBLISH_TOKEN).
set -euo pipefail
tag=${1:?usage: publish-update.sh vX.Y.Z}
repo=freefrank/z-sync
url=${ZSYNC_LOG_URL:-https://zsync.zkx.ca}
token=${PUBLISH_TOKEN:-$(grep '^publishToken=' ~/.android/zsync-release.properties | cut -d= -f2-)}
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
gh release download "$tag" --repo "$repo" --pattern '*.apk' --dir "$dir"
gh release view "$tag" --repo "$repo" --json body -q .body > "$dir/notes.md"
# versionCode is the run number of the workflow run that built the tag, plus 100 (see build.yml).
run=$(gh run list --repo "$repo" --branch "$tag" --workflow build.yml --limit 1 --json number -q '.[0].number')
code=$((run + 100))
cd "$dir" # relative names: curl on Windows cannot read /tmp paths
apk=$(ls *.apk)
curl -fsS -X POST -H "Authorization: Bearer $token" \
  -F "code=$code" \
  -F "name=${tag#v}" \
  -F "notes=<notes.md" \
  -F "apk=@$apk;type=application/vnd.android.package-archive" \
  "$url/release"
echo
