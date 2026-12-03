#!/usr/bin/env bash
# The pull request screenshot report (AGENTS.md "Screenshot report"): a review aid that never fails on what it finds.
#
#   screenshot_report.sh compare <before dir> <after dir> <out dir> [image url]
#     Compares two renders of build/screenshots by pixels (ImageMagick) and writes <out dir>/report.md, with a table of
#     the changed screens and lists of the new and removed ones, and copies only those images into
#     <out dir>/images/{before,after}/<variant>/<name>.png. With an image url, the report shows the images from there;
#     without one, it names the screens and points to the run's artifact.
#
#   screenshot_report.sh publish <out dir> <pr number>
#     Pushes <out dir>/images to pr-<n>/<sha>/ on the ci-screenshots branch, replacing the pull request's older images
#     and pruning closed pull requests', then creates or updates the pull request's one report comment.
#     Environment: GH_TOKEN, REPO (owner/name), IMAGE_PATH (pr-<n>/<sha>, as in the image url).
set -euo pipefail

marker='<!-- alba-screenshot-report -->'
branch=ci-screenshots

# "dark/gallery.png" -> "gallery (dark)"
label() { local name="${1##*/}"; printf '%s (%s)' "${name%.png}" "${1%%/*}"; }

img() { printf '<img src="%s/%s/%s" width="260">' "$url" "$1" "$2"; }

compare_renders() {
  local before="$1" after="$2" out="$3"
  url="${4:-}"
  local changed=() added=() removed=() path
  command -v compare >/dev/null || { echo "::error::ImageMagick's compare is needed." >&2; exit 1; }
  rm -rf "$out" && mkdir -p "$out/images"
  while IFS= read -r path; do
    if [ ! -f "$before/$path" ]; then
      added+=("$path")
    elif [ ! -f "$after/$path" ]; then
      removed+=("$path")
    # Renders are deterministic, so most screens are byte for byte the same; the rest are compared by pixels.
    elif cmp -s "$before/$path" "$after/$path" || compare -metric AE "$before/$path" "$after/$path" null: 2>/dev/null; then
      continue
    else
      changed+=("$path")
    fi
    for side in before after; do
      local dir="$before"; [ "$side" = after ] && dir="$after"
      if [ -f "$dir/$path" ]; then mkdir -p "$out/images/$side/$(dirname "$path")" && cp "$dir/$path" "$out/images/$side/$path"; fi
    done
  done < <(for dir in "$before" "$after"; do [ -d "$dir" ] && (cd "$dir" && find . -name '*.png' | sed 's|^\./||'); done | sort -u)

  {
    echo "$marker"
    echo '### Screenshot report'
    echo
    if [ $(( ${#changed[@]} + ${#added[@]} + ${#removed[@]} )) -eq 0 ]; then
      echo "No screen changed against the base${BASE_SHA:+ $BASE_SHA}."
    else
      echo "Changed: ${#changed[@]}, new: ${#added[@]}, removed: ${#removed[@]}, against the base${BASE_SHA:+ $BASE_SHA}." \
        "Rendered on Linux by the screenshot tests; this report never fails the build."
      [ -n "$url" ] || echo "The images are in this run's \`screenshot-report\` artifact."
      if [ ${#changed[@]} -gt 0 ]; then
        echo
        if [ -n "$url" ]; then echo '| Screen | Before | After |'; echo '|---|---|---|'; else echo '| Changed screen |'; echo '|---|'; fi
        for path in "${changed[@]}"; do
          if [ -n "$url" ]; then echo "| $(label "$path") | $(img before "$path") | $(img after "$path") |"
          else echo "| $(label "$path") |"; fi
        done
      fi
      for kind in new removed; do
        local list=("${added[@]}") side=after
        [ "$kind" = removed ] && list=("${removed[@]}") side=before
        [ ${#list[@]} -gt 0 ] || continue
        echo
        echo "**${kind^} screens**"
        echo
        for path in "${list[@]}"; do
          if [ -n "$url" ]; then echo "- $(label "$path")<br>$(img "$side" "$path")"; else echo "- $(label "$path")"; fi
        done
      done
    fi
  } > "$out/report.md"
  echo "changes=$(( ${#changed[@]} + ${#added[@]} + ${#removed[@]} ))" >> "${GITHUB_OUTPUT:-/dev/null}"
}

publish() {
  local out="$1" pr="$2" remote="https://x-access-token:${GH_TOKEN}@github.com/${REPO}.git" git_dir open folder lease
  if [ -n "$(ls -A "$out/images")" ]; then
    git_dir="$(mktemp -d)"
    git -C "$git_dir" init -q
    git -C "$git_dir" config user.name 'github-actions[bot]'
    git -C "$git_dir" config user.email '41898282+github-actions[bot]@users.noreply.github.com'
    open="$(gh api --paginate "repos/$REPO/pulls?state=open&per_page=100" --jq '.[].number')"
    # The branch is one commit, rewritten each time, so old images do not pile up in history. The lease makes a
    # concurrent publish for another pull request retry on top of this one instead of dropping its images.
    for attempt in 1 2 3 4 5; do
      lease=''
      git -C "$git_dir" read-tree --empty
      if git -C "$git_dir" fetch -q --depth=1 "$remote" "$branch" 2>/dev/null; then
        lease="$(git -C "$git_dir" rev-parse FETCH_HEAD)"
        git -C "$git_dir" read-tree FETCH_HEAD
        for folder in $(git -C "$git_dir" ls-tree --name-only FETCH_HEAD); do
          if [ "$folder" = "pr-$pr" ] || ! grep -qx "${folder#pr-}" <<< "$open"; then
            git -C "$git_dir" rm -rq --cached "$folder"
          fi
        done
      fi
      rm -rf "${git_dir:?}/pr-$pr" && mkdir -p "$git_dir/$IMAGE_PATH" && cp -R "$out/images/." "$git_dir/$IMAGE_PATH/"
      git -C "$git_dir" add "pr-$pr"
      local commit
      commit="$(git -C "$git_dir" commit-tree "$(git -C "$git_dir" write-tree)" -m "Screenshot report images for open pull requests")"
      if git -C "$git_dir" push -q --force-with-lease="refs/heads/$branch:$lease" "$remote" "$commit:refs/heads/$branch"; then
        break
      fi
      [ "$attempt" -lt 5 ] || { echo "::error::Could not push the images to $branch." >&2; exit 1; }
      sleep $(( attempt * 3 ))
    done
  fi

  local id
  id="$(gh api --paginate "repos/$REPO/issues/$pr/comments" \
    --jq ".[] | select(.user.login == \"github-actions[bot]\" and (.body | startswith(\"$marker\"))) | .id" | head -n 1)"
  if [ -n "$id" ]; then
    gh api -X PATCH "repos/$REPO/issues/comments/$id" -F body=@"$out/report.md" > /dev/null
  else
    gh api "repos/$REPO/issues/$pr/comments" -F body=@"$out/report.md" > /dev/null
  fi
}

case "${1:-}" in
  compare) compare_renders "$2" "$3" "$4" "${5:-}" ;;
  publish) publish "$2" "$3" ;;
  *) echo "Usage: screenshot_report.sh compare <before> <after> <out> [image url] | publish <out> <pr number>" >&2; exit 2 ;;
esac
