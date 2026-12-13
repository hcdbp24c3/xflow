#!/usr/bin/env bash
# Publishes the two native APKs to one rolling prerelease (default tag
# native-latest): creates it the first time, then replaces its assets, notes
# and tag target on every later master build. Never creates a new release
# per commit. Requires GH_TOKEN, GH_REPO and GITHUB_SHA in the environment.
set -euo pipefail

TAG="${RELEASE_TAG:-native-latest}"
TITLE="${RELEASE_TITLE:-XFlow Native (latest)}"
: "${GH_REPO:?GH_REPO is required}"
: "${GITHUB_SHA:?GITHUB_SHA is required}"
if [ "$#" -lt 1 ]; then
  echo "::error::No APK assets given to publish."
  exit 1
fi
for asset in "$@"; do
  if [ ! -f "$asset" ]; then
    echo "::error::APK asset not found: $asset"
    exit 1
  fi
done

NOTES_FILE="${RELEASE_NOTES_FILE:-}"
if [ -z "$NOTES_FILE" ]; then
  NOTES_FILE="$(mktemp)"
  trap 'rm -f "$NOTES_FILE"' EXIT
  {
    echo "Rolling prerelease of the native (Kotlin) XFlow app, rebuilt from \`master\`."
    echo
    echo "- Commit: \`$GITHUB_SHA\`"
    echo "- Built (UTC): $(date -u '+%Y-%m-%d %H:%M')"
    if [ -n "${GITHUB_RUN_ID:-}" ]; then
      echo "- Workflow run: https://github.com/$GH_REPO/actions/runs/$GITHUB_RUN_ID"
    fi
    echo "- Package: \`com.alchemistaloha.xflow.kt\` (installs next to the Flutter app),"
    echo "  signed with the fixed CI test key, so each build installs over the previous one."
    echo
    echo "Which APK?"
    echo
    echo "- \`xflow-native-arm64-v8a.apk\` — most phones from the last decade (64-bit ARM)."
    echo "- \`xflow-native-armeabi-v7a.apk\` — older 32-bit ARM devices."
  } > "$NOTES_FILE"
fi

if gh release view "$TAG" --repo "$GH_REPO" >/dev/null 2>&1; then
  echo "Updating rolling prerelease $TAG to $GITHUB_SHA"
  # Assets first, then notes, then move the tag: a failure midway leaves the
  # tag pointing at the previous build rather than at a half-updated one.
  gh release upload "$TAG" "$@" --clobber --repo "$GH_REPO"
  gh release edit "$TAG" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --prerelease \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
  gh api --method PATCH "repos/$GH_REPO/git/refs/tags/$TAG" \
    -f "sha=$GITHUB_SHA" -F "force=true" >/dev/null
else
  echo "Creating rolling prerelease $TAG at $GITHUB_SHA"
  gh release create "$TAG" "$@" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --prerelease \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
fi

gh release view "$TAG" --repo "$GH_REPO" \
  --json url,tagName,isPrerelease \
  --jq '"Published \(.tagName) (prerelease=\(.isPrerelease)): \(.url)"'
