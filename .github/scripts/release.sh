#!/usr/bin/env bash
# Release helpers shared by release.yml and release-selftest.sh.
# Usage: release.sh <command> [args]. Run from the repository root.
set -euo pipefail

MAVEN_BASE="${MAVEN_BASE:-}"
MAVEN_GROUP_PATH="so/alaz/conduit"
MAVEN_MODULES=(conduit-api conduit-test-fixtures)
BRIDGES=(essentialsx playerpoints)
GRADLEW="${GRADLEW:-./gradlew}"
CHANGELOG="${CHANGELOG:-CHANGELOG.md}"

die() {
  echo "$*" >&2
  exit 1
}

is_snapshot() {
  case "$1" in
    *SNAPSHOT) return 0 ;;
    *) return 1 ;;
  esac
}

# Mirrors the repository choice in build.gradle.kts unless MAVEN_BASE overrides it.
maven_base() {
  local version="$1"
  if [ -n "$MAVEN_BASE" ]; then
    echo "$MAVEN_BASE"
  elif is_snapshot "$version"; then
    echo "https://repo.alaz.so/snapshots"
  else
    echo "https://repo.alaz.so/releases"
  fi
}

bridge_assets() {
  local version="$1" bridge
  for bridge in "${BRIDGES[@]}"; do
    echo "conduit-bridge-${bridge}-${version}.jar"
  done
}

assets() {
  local version="$1"
  echo "conduit-${version}.jar"
  echo "conduit-api-${version}.jar"
  echo "conduit-${version}-javadoc.jar"
  echo "conduit-api-${version}-javadoc.jar"
  echo "conduit-${version}-javadoc.zip"
  echo "conduit-api-${version}-javadoc.zip"
  bridge_assets "$version"
}

stage() {
  local version="$1" staging="$2" bridge
  rm -rf "$staging"
  mkdir -p "$staging"
  local out
  out="$(cd "$staging" && pwd)"

  cp "conduit-core/build/libs/conduit-core-${version}.jar" "$out/conduit-${version}.jar"
  cp "conduit-api/build/libs/conduit-api-${version}.jar" "$out/conduit-api-${version}.jar"
  cp "conduit-core/build/libs/conduit-core-${version}-javadoc.jar" "$out/conduit-${version}-javadoc.jar"
  cp "conduit-api/build/libs/conduit-api-${version}-javadoc.jar" "$out/conduit-api-${version}-javadoc.jar"
  for bridge in "${BRIDGES[@]}"; do
    cp "bridges/bridge-${bridge}/build/libs/bridge-${bridge}-${version}.jar" \
      "$out/conduit-bridge-${bridge}-${version}.jar"
  done

  (cd "conduit-core/build/docs/javadoc" && zip -rq "$out/conduit-${version}-javadoc.zip" .)
  (cd "conduit-api/build/docs/javadoc" && zip -rq "$out/conduit-api-${version}-javadoc.zip" .)

  verify_staged "$version" "$staging"
}

verify_staged() {
  local version="$1" staging="$2" expected actual
  expected="$(assets "$version" | LC_ALL=C sort)"
  actual="$(ls -1 "$staging" | LC_ALL=C sort)"
  if [ "$expected" != "$actual" ]; then
    echo "Staged files do not match the expected asset list." >&2
    echo "Expected:" >&2
    echo "$expected" >&2
    echo "Staged:" >&2
    echo "$actual" >&2
    exit 1
  fi
  local name
  while IFS= read -r name; do
    [ -s "$staging/$name" ] || die "Staged asset is empty: $name"
  done <<< "$expected"
}

inspect() {
  local version="$1" staging="$2" name entries
  while IFS= read -r name; do
    entries="$(unzip -Z1 "$staging/$name")"
    if grep -q '^so/alaz/conduit/api/' <<< "$entries"; then
      die "$name bundles Conduit API classes (so/alaz/conduit/api/)"
    fi
    grep -qx 'paper-plugin.yml' <<< "$entries" || die "$name has no paper-plugin.yml"
    echo "$name: no so/alaz/conduit/api/ entries, paper-plugin.yml present"
  done < <(bridge_assets "$version")
}

missing_assets() {
  local version="$1" tag="$2" present name
  if gh release view "$tag" >/dev/null 2>&1; then
    present="$(gh release view "$tag" --json assets -q '.assets[] | select(.state == "uploaded") | .name')"
  else
    present=""
  fi
  while IFS= read -r name; do
    grep -qxF "$name" <<< "$present" || echo "$name"
  done < <(assets "$version")
}

maven_file_present() {
  local url="$1" code
  code="$(curl -sS -o /dev/null -I -w '%{http_code}' "$url")" || die "Could not reach $url"
  case "$code" in
    200) return 0 ;;
    404) return 1 ;;
    *) die "Unexpected HTTP $code for $url" ;;
  esac
}

missing_modules() {
  local version="$1" module dir
  for module in "${MAVEN_MODULES[@]}"; do
    dir="$(maven_base "$version")/${MAVEN_GROUP_PATH}/${module}/${version}"
    if is_snapshot "$version"; then
      # A snapshot deploy writes timestamped file names, so only the version metadata has a fixed name.
      maven_file_present "${dir}/maven-metadata.xml" && continue
    elif maven_file_present "${dir}/${module}-${version}.pom" && maven_file_present "${dir}/${module}-${version}.jar"; then
      continue
    fi
    echo "$module"
  done
}

publish_release() {
  local version="$1" tag="$2" sha="$3" staging="$4" notes="$5" missing name
  local files=()
  verify_staged "$version" "$staging"
  if gh release view "$tag" >/dev/null 2>&1; then
    missing="$(missing_assets "$version" "$tag")"
    if [ -n "$missing" ]; then
      while IFS= read -r name; do
        files+=("$staging/$name")
      done <<< "$missing"
      # --clobber replaces a same-named asset record left by an interrupted upload.
      gh release upload "$tag" "${files[@]}" --clobber
    else
      echo "Release $tag already has every expected asset."
    fi
  else
    gh release create "$tag" \
      --target "$sha" \
      --title "Conduit ${version}" \
      --notes-file "$notes" \
      "$staging"/*
  fi
  missing="$(missing_assets "$version" "$tag")"
  if [ -n "$missing" ]; then
    echo "Release $tag is missing assets after upload:" >&2
    echo "$missing" >&2
    exit 1
  fi
}

publish_modules() {
  local version="$1" module missing
  missing="$(missing_modules "$version")"
  if [ -z "$missing" ]; then
    echo "All Maven modules are already published at ${version}."
    return 0
  fi
  while IFS= read -r module; do
    "$GRADLEW" ":${module}:publishLibraryPublicationToAlazsoRepository" \
      --no-configuration-cache \
      --stacktrace
  done <<< "$missing"
  missing="$(missing_modules "$version")"
  if [ -n "$missing" ]; then
    echo "Maven modules still missing at ${version} after publish:" >&2
    echo "$missing" >&2
    exit 1
  fi
}

descriptor_value() {
  sed -n "s/^$2: *//p" "bridges/bridge-$1/src/main/resources/paper-plugin.yml" | tr -d '"[:space:]'
}

# Prints the body of the "## [<version>]" section of $CHANGELOG without leading or trailing blank lines.
# The section ends at the next level 2 heading or at the first link reference definition.
changelog() {
  local version="${1:-}" body status=0
  [ -n "$version" ] || die "Usage: release.sh changelog <version>"
  [ -f "$CHANGELOG" ] || die "Changelog file not found: $CHANGELOG"
  body="$(awk -v heading="## [${version}]" '
    { sub(/\r$/, "") }
    !found {
      if (index($0, heading) == 1) {
        rest = substr($0, length(heading) + 1)
        if (rest == "" || rest ~ /^[ \t]/) found = 1
      }
      next
    }
    done { next }
    /^## / || /^\[[^]]*\]:/ { done = 1; next }
    /^[ \t]*$/ { if (started) blanks++; next }
    {
      while (blanks > 0) { print ""; blanks-- }
      started = 1
      if ($0 !~ /^#/) content = 1
      print
    }
    END {
      if (!found) exit 3
      if (!content) exit 4
    }
  ' "$CHANGELOG")" || status=$?
  case "$status" in
    0) ;;
    3) die "$CHANGELOG has no \"## [${version}]\" section" ;;
    4) die "The \"## [${version}]\" section of $CHANGELOG has no entries" ;;
    *) die "Could not read $CHANGELOG" ;;
  esac
  printf '%s\n' "$body"
}

# Adds one "#" to every Markdown heading outside fenced code blocks.
demote_headings() {
  awk '
    /^(```|~~~)/ { fence = !fence }
    !fence && /^#+ / { $0 = "#" $0 }
    { print }
  '
}

notes() {
  local version="$1" essentials playerpoints paper changes
  essentials="$(sed -n 's/.*"net\.essentialsx:EssentialsX:\([^"]*\)".*/\1/p' bridges/bridge-essentialsx/build.gradle.kts)"
  playerpoints="$(sed -n 's/^val playerPointsVersion = "\([^"]*\)".*/\1/p' build.gradle.kts)"
  paper="$(descriptor_value essentialsx api-version)"
  [ -n "$essentials" ] || die "Could not read the EssentialsX version"
  [ -n "$playerpoints" ] || die "Could not read the PlayerPoints version"
  [ -n "$paper" ] || die "Could not read the bridge api-version"
  # A failed command substitution inside the heredoc below would not stop the script.
  changes="$(changelog "$version")" || exit 1
  changes="$(demote_headings <<< "$changes")"

  cat <<EOF
## Conduit ${version}

Version \`${version}\` from \`gradle.properties\` (also injected into \`paper-plugin.yml\` at build time).

### Changes

${changes}

### Artifacts

| File | Description |
| --- | --- |
| \`conduit-${version}.jar\` | Conduit plugin for Paper (bundles the API) |
| \`conduit-bridge-essentialsx-${version}.jar\` | EssentialsX economy bridge plugin |
| \`conduit-bridge-playerpoints-${version}.jar\` | PlayerPoints economy bridge plugin |
| \`conduit-api-${version}.jar\` | Standalone API library for bridge authors |
| \`conduit-${version}-javadoc.jar\` | Javadoc JAR for the runtime module |
| \`conduit-api-${version}-javadoc.jar\` | Javadoc JAR for the API module |
| \`conduit-${version}-javadoc.zip\` | Browseable HTML Javadoc for the runtime |
| \`conduit-api-${version}-javadoc.zip\` | Browseable HTML Javadoc for the API |

### Bridges

A bridge is its own plugin jar. Put it in \`plugins/\` next to \`conduit-${version}.jar\` and the plugin it bridges. The Limits column gives each bridge's \`folia-supported\` flag, and \`README.md\` lists the servers each jar ran on.

| File | Requires | Limits |
| --- | --- | --- |
| \`conduit-bridge-essentialsx-${version}.jar\` | Paper ${paper}, Conduit ${version}, EssentialsX (built against ${essentials}) | \`folia-supported: $(descriptor_value essentialsx folia-supported)\`. One currency, always reported with two fractional digits. A transfer is a debit followed by a credit: compensated, not atomic, and a failed compensation reports \`Indeterminate\`. |
| \`conduit-bridge-playerpoints-${version}.jar\` | Paper ${paper}, Conduit ${version}, PlayerPoints (built against ${playerpoints}) | \`folia-supported: $(descriptor_value playerpoints folia-supported)\`. One whole-number currency, amounts up to 2147483647. No pre-flight checks. A balance PlayerPoints cannot load reads as zero. |

### Maven

\`so.alaz.conduit:conduit-api:${version}\` and \`so.alaz.conduit:conduit-test-fixtures:${version}\` are published to \`$(maven_base "$version")\`.
EOF
}

command="${1:-}"
[ -n "$command" ] || die "Usage: release.sh <command> [args]"
shift
case "$command" in
  assets) assets "$@" ;;
  stage) stage "$@" ;;
  verify-staged) verify_staged "$@" ;;
  inspect) inspect "$@" ;;
  missing-assets) missing_assets "$@" ;;
  missing-modules) missing_modules "$@" ;;
  maven-base) maven_base "$@" ;;
  publish-release) publish_release "$@" ;;
  publish-modules) publish_modules "$@" ;;
  changelog) changelog "$@" ;;
  notes) notes "$@" ;;
  *) die "Unknown command: $command" ;;
esac
