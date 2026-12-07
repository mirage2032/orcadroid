#!/usr/bin/env bash
# CI gate: the app version must be new. Every successful master build is tagged v<versionName>; this fails when
# that tag exists already or versionCode is not above the last tagged build's (Android refuses to update otherwise).
set -euo pipefail
cd "$(dirname "$0")/.."
read_version() { sed -n "s/.*$1 = \"\{0,1\}\([^\"]*\)\"\{0,1\}\$/\1/p" | head -1; }
NAME=$(read_version versionName < app/build.gradle.kts)
CODE=$(read_version versionCode < app/build.gradle.kts)
echo "version: $NAME (code $CODE)"
git fetch -q --tags origin 2>/dev/null || true
if git rev-parse -q --verify "refs/tags/v$NAME" >/dev/null; then
  echo "::error file=app/build.gradle.kts::versionName $NAME was already built (tag v$NAME). Bump versionName and versionCode."
  exit 1
fi
LAST=$(git tag --list 'v*' --sort=-creatordate | head -1)
if [ -n "$LAST" ]; then
  LAST_CODE=$(git show "$LAST:app/build.gradle.kts" | read_version versionCode)
  if [ "$CODE" -le "$LAST_CODE" ]; then
    echo "::error file=app/build.gradle.kts::versionCode $CODE must be above $LAST_CODE (last build, $LAST)."
    exit 1
  fi
fi
echo "name=$NAME" >> "${GITHUB_OUTPUT:-/dev/null}"
