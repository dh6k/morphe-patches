#!/usr/bin/env bash
set -euo pipefail

# Resolves the latest Brave Android release for a given channel that actually
# has the requested APK asset uploaded (default: BraveMonoarm64.apk), falling
# back to previous releases when the newest release is still incomplete.
#
# Usage: resolve_brave_release.sh <release-android|beta-android|nightly-android> [asset_name]

channel=${1:?Usage: resolve_brave_release.sh <release-android|beta-android|nightly-android> [asset_name]}
asset=${2:-BraveMonoarm64.apk}
repo=${BRAVE_REPO:-brave/brave-browser}
api_base=${GITHUB_API_BASE:-https://api.github.com}

case "$channel" in
  release-android) release_prefix="Release" ;;
  beta-android) release_prefix="Beta" ;;
  nightly-android) release_prefix="Nightly" ;;
  *)
    echo "::error::Unsupported Brave channel '${channel}' (expected release-android, beta-android, or nightly-android)" >&2
    exit 1
    ;;
esac

gh_api() {
  local url=$1
  local headers=(-H "Accept: application/vnd.github+json")
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    headers+=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
  fi
  curl -fsSL --connect-timeout 15 --retry 3 --retry-delay 2 "${headers[@]}" "$url"
}

find_uploaded_asset() {
  local release_id=$1
  local page=1 page_count assets_json asset_url
  while :; do
    assets_json=$(gh_api "${api_base}/repos/${repo}/releases/${release_id}/assets?per_page=100&page=${page}") || return 2
    page_count=$(jq -e 'length' <<<"$assets_json") || return 2
    asset_url=$(jq -r --arg asset "$asset" '
      first(.[] | select(.name == $asset and (.state // "uploaded") == "uploaded") | .browser_download_url // empty) // empty
    ' <<<"$assets_json")
    if [ -n "$asset_url" ]; then
      printf '%s\n' "$asset_url"
      return 0
    fi
    if [ "$page_count" -lt 100 ]; then
      return 1
    fi
    page=$((page + 1))
  done
}

page=1
found_channel_release=false

while :; do
  page_json=$(gh_api "${api_base}/repos/${repo}/releases?per_page=100&page=${page}")
  page_count=$(jq -e 'length' <<<"$page_json")

  mapfile -t releases < <(jq -c --arg prefix "$release_prefix" '
    .[] | select((.name // "") | startswith($prefix + " v"))
  ' <<<"$page_json")

  for release_json in "${releases[@]+"${releases[@]}"}"; do
    found_channel_release=true
    release_id=$(jq -e -r '.id // empty' <<<"$release_json") || continue
    tag=$(jq -e -r '.tag_name // empty' <<<"$release_json") || tag=""
    version=${tag#v}

    if ! [[ $version =~ ^[0-9]+([.][0-9]+)+$ ]]; then
      echo "Skipping Brave ${release_prefix} release with unexpected tag: ${tag:-<empty>}" >&2
      continue
    fi

    if asset_url=$(find_uploaded_asset "$release_id"); then
      echo "Resolved Brave ${release_prefix} ${tag} (${asset_url})" >&2
      if [ -n "${GITHUB_OUTPUT:-}" ]; then
        {
          echo "tag=${tag}"
          echo "version=${version}"
          echo "download_url=${asset_url}"
        } >>"$GITHUB_OUTPUT"
      fi
      printf 'tag=%s\nversion=%s\ndownload_url=%s\n' "$tag" "$version" "$asset_url"
      exit 0
    else
      rc=$?
      if [ "$rc" -ne 1 ]; then
        echo "::error::Failed to query assets for Brave ${release_prefix} ${tag}" >&2
        exit 1
      fi
    fi

    echo "Brave ${release_prefix} ${tag} is not ready: asset '${asset}' is missing; falling back to previous release" >&2
  done

  if [ "$page_count" -lt 100 ]; then
    break
  fi
  page=$((page + 1))
done

if [ "$found_channel_release" = false ]; then
  echo "::error::Could not find any '${release_prefix}' release in '${repo}'" >&2
else
  echo "::error::Could not find any '${release_prefix}' release with uploaded asset '${asset}' in '${repo}'" >&2
fi
exit 1
