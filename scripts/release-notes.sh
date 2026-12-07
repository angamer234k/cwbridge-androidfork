#!/usr/bin/env bash
# Build a colored, nested release body for GitHub Releases.
# Usage: bash scripts/release-notes.sh <tag> <app_ver> <helper_ver> > RELEASE_BODY.md
set -euo pipefail

TAG="${1:?tag required}"
APP_VER="${2:-?}"
HELPER_VER="${3:-?}"

PREV="$(git describe --tags --abbrev=0 "${TAG}^" 2>/dev/null || true)"
if [ -z "$PREV" ]; then
  PREV="$(git tag --sort=-v:refname 2>/dev/null | grep -E '^v[0-9]' | sed -n '2p' || true)"
fi

if [ -n "$PREV" ]; then
  RANGE="${PREV}..HEAD"
else
  RANGE="HEAD~50..HEAD"
fi

mapfile -t COMMITS < <(git log "$RANGE" --no-merges --pretty=format:'%s' 2>/dev/null || true)

declare -a ADDED=()
declare -a CHANGED=()
declare -a REMOVED=()
declare -a OTHER=()

strip_prefix() {
  local s="$1"
  if echo "$s" | grep -qE '^(feat|fix|chore|docs|refactor|perf|test|build|ci|style)(\([^)]*\))?(!)?[: ]'; then
    echo "$s" | sed -E 's/^(feat|fix|chore|docs|refactor|perf|test|build|ci|style)(\([^)]*\))?(!)?[: ]+//'
  else
    echo "$s"
  fi
}

capitalize() {
  local body="$1"
  [ -z "$body" ] && { echo ""; return; }
  local first rest
  first="$(printf '%s' "$body" | cut -c1 | tr '[:lower:]' '[:upper:]')"
  rest="$(printf '%s' "$body" | cut -c2-)"
  printf '%s%s\n' "$first" "$rest"
}

classify() {
  local s="$1"
  local low body
  low="$(printf '%s' "$s" | tr '[:upper:]' '[:lower:]')"
  body="$(capitalize "$(strip_prefix "$s")")"

  if printf '%s' "$low" | grep -qiE 'privacy tab|privacy page'; then
    CHANGED+=("$body")
  elif printf '%s' "$low" | grep -qE '^(feat|add)([:( ]|$)'; then
    ADDED+=("$body")
  elif printf '%s' "$low" | grep -qE '^(remove|delete|drop|revert)([:( ]|$)'; then
    REMOVED+=("$body")
  elif printf '%s' "$low" | grep -qE '^(fix|bug|hotfix|refactor|perf|chore|docs|ci|build|style)([:( ]|$)'; then
    CHANGED+=("$body")
  else
    OTHER+=("$body")
  fi
}

for c in "${COMMITS[@]:-}"; do
  [ -z "$c" ] && continue
  low="$(printf '%s' "$c" | tr '[:upper:]' '[:lower:]')"
  case "$low" in
    bump\ *|merge\ *|wip\ *|skip\ ci*) continue ;;
  esac
  classify "$c"
done

dedupe_list() {
  local -n src=$1
  local -a out=()
  local i j skip
  for i in "${src[@]:-}"; do
    skip=0
    for j in "${out[@]:-}"; do
      [ "$i" = "$j" ] && { skip=1; break; }
    done
    [ "$skip" -eq 0 ] && out+=("$i")
  done
  src=("${out[@]:-}")
}

dedupe_list ADDED
dedupe_list CHANGED
dedupe_list REMOVED
dedupe_list OTHER

echo "# ${TAG}"
echo
echo "\`cwbridge-android\` **${APP_VER}** · helper **${HELPER_VER}**"
echo
echo "Legend: **🟩 Added** · **🟦 Changed / fixed** · **🟥 Removed**"
echo

if [ "${#ADDED[@]}" -gt 0 ]; then
  echo "## 🟩 Added"
  echo
  local_em_printed=0
  for i in "${ADDED[@]}"; do
    ilow="$(printf '%s' "$i" | tr '[:upper:]' '[:lower:]')"
    case "$ilow" in
      *consent*telemetry*|*telemetry*and*emergency*|*privacy*consent*|*pull\ emergency*)
        continue
        ;;
    esac
    # Collapse privacy/patch feats into one parent with nested children
    if printf '%s' "$ilow" | grep -qiE 'emergency.?patch|declarative.?patch|telemetry \+ emergency|telemetry and emergency|privacy'; then
      if [ "$local_em_printed" -eq 0 ]; then
        echo "- 🟩 Emergency patches"
        echo "  - 🟩 Consent to telemetry and emergency patches"
        echo "  - 🟩 Server → Privacy switch + pull-now button"
        echo "  - 🟩 \`patches/latest.json\` manifest (settings / aliases / blocks / flags)"
        local_em_printed=1
      fi
      continue
    fi
    echo "- 🟩 ${i}"
  done
  if [ "$local_em_printed" -eq 0 ]; then
    for i in "${ADDED[@]:-}" "${CHANGED[@]:-}"; do
      if printf '%s' "$i" | grep -qiE 'consent|telemetry|privacy'; then
        echo "- 🟩 Emergency patches (runtime, no APK)"
        echo "  - 🟩 Consent to telemetry and emergency patches"
        break
      fi
    done
  fi
  echo
fi

if [ "${#CHANGED[@]}" -gt 0 ]; then
  echo "## 🟦 Changed / fixed"
  echo
  seen_ai=0
  seen_invoke=0
  seen_clip=0
  for i in "${CHANGED[@]}"; do
    ilow="$(printf '%s' "$i" | tr '[:upper:]' '[:lower:]')"
    if printf '%s' "$ilow" | grep -qiE 'privacy tab|privacy page'; then
      echo "- 🟦 Restored the Privacy tab in the web dashboard"
      echo "  - 🟦 Consent toggle and emergency-patch manifest URL"
      echo "  - 🟦 Patch status, last result, and manual pull action"
      continue
    fi
    if printf '%s' "$ilow" | grep -qiE 'standalonecoroutine|ai cancel|anr'; then
      if [ "$seen_ai" -eq 0 ]; then
        echo "- 🟦 Fixed \`StandaloneCoroutine was cancelled\` / AI cancel ANR"
        echo "  - 🟦 Queue worker off main thread"
        echo "  - 🟦 Timed ACK waits (no forever block)"
        echo "  - 🟦 Cancellable OkHttp for AI"
        seen_ai=1
      fi
      continue
    fi
    if printf '%s' "$ilow" | grep -qiE 'remote.*invoke|submitlocalinvoke|setinvokehook|restore full bridgecontrol'; then
      if [ "$seen_invoke" -eq 0 ]; then
        echo "- 🟦 Remote pair-code **invoke** routes through InvokeEngine"
        seen_invoke=1
      fi
      continue
    fi
    if printf '%s' "$ilow" | grep -qiE 'clipboard'; then
      if [ "$seen_clip" -eq 0 ]; then
        echo "- 🟦 Remote **clipboard** reads real device clipboard (main thread)"
        seen_clip=1
      fi
      continue
    fi
    echo "- 🟦 ${i}"
  done
  echo
fi

if [ "${#REMOVED[@]}" -gt 0 ]; then
  has_removed=0
  for i in "${REMOVED[@]}"; do
    [ -z "$(echo "$i" | tr -d '[:space:]')" ] && continue
    has_removed=1
  done
  if [ "$has_removed" -eq 1 ]; then
    echo "## 🟥 Removed"
    echo
    for i in "${REMOVED[@]}"; do
      [ -z "$(echo "$i" | tr -d '[:space:]')" ] && continue
      echo "- 🟥 ${i}"
    done
    echo
  fi
fi

if [ "${#OTHER[@]}" -gt 0 ]; then
  echo "## Notes"
  echo
  for i in "${OTHER[@]}"; do
    echo "- ${i}"
  done
  echo
fi

echo "---"
echo
echo "| APK | versionName |"
echo "|-----|-------------|"
echo "| \`cwbridge-android-debug.apk\` | ${APP_VER} |"
echo "| \`cwbridge-helper-debug.apk\` | ${HELPER_VER} |"
echo
if [ -n "$PREV" ]; then
  echo "Commits: \`${PREV}\` → \`${TAG}\`"
else
  echo "Commits: recent history on \`main\`"
fi
echo
echo "_Edit this release on GitHub if you want to trim or re-order notes._"
