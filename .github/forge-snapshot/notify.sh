#!/usr/bin/env bash
# Comments on REVIEW_ISSUE when the snapshot run starts to fail, when it passes again, and when Forge has a release
# newer than the one CI tests. Says nothing otherwise.
set -euo pipefail
[[ "$REVIEW_ISSUE" =~ ^[0-9]+$ ]]
[[ "$VERSION" =~ ^[0-9A-Z.-]*$ ]]
endpoint="repos/$GITHUB_REPOSITORY/issues/$REVIEW_ISSUE/comments"
run="$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID"
comments=$(gh api --paginate "$endpoint?per_page=100" --jq '.[] | select(.user.login == "github-actions[bot]") | .body')
comment() {
  gh api --method POST "$endpoint" --raw-field "body=$1" --silent
}

if [ "$RESULT" = success ] || [ "$RESULT" = failure ]; then
  last=$(grep -o '<!-- forge-snapshot:[a-z]* -->' <<< "$comments" | tail -1 || true)
  marker="<!-- forge-snapshot:$RESULT -->"
  if [ "$RESULT" = failure ] && [ "$last" != "$marker" ]; then
    comment "The bridge fails against Forge ${VERSION:-snapshot}. [Run]($run)."$'\n\n'"$marker"
  elif [ "$RESULT" = success ] && [ "$last" = '<!-- forge-snapshot:failure -->' ]; then
    comment "The bridge passes again, against Forge $VERSION. [Run]($run) with the files."$'\n\n'"$marker"
  fi
fi

tested=$(sed -n 's/^  FORGE_VERSION: *//p' .github/workflows/ci.yml | tr -d '\r')
latest=$(gh api 'repos/Card-Forge/forge/releases?per_page=30' --jq '.[].tag_name | select(test("^forge-[0-9]+(\\.[0-9]+)+$")) | ltrimstr("forge-")' | sort -V | tail -1)
marker="<!-- forge-release:$latest -->"
if [ -n "$latest" ] && [ "$latest" != "$tested" ] && [[ "$comments" != *"$marker"* ]] && [ "$(printf '%s\n' "$tested" "$latest" | sort -V | tail -1)" = "$latest" ]; then
  comment "Forge $latest is out. CI tests the bridge against $tested. https://github.com/Card-Forge/forge/releases/tag/forge-$latest"$'\n\n'"$marker"
fi
