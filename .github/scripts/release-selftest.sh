#!/usr/bin/env bash
# Exercises release.sh against stub gh, curl and gradlew in a temporary tree.
# Needs zip and unzip on PATH. Touches no network and no real release.
set -euo pipefail

SCRIPT="$(cd "$(dirname "$0")" && pwd)/release.sh"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
VERSION="9.9.9"
TAG="v${VERSION}"
SHA="0123456789abcdef0123456789abcdef01234567"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

export GH_STATE="$WORK/gh"
export MAVEN_STATE="$WORK/maven"
export MAVEN_BASE="https://maven.invalid/releases"
export GRADLE_LOG="$WORK/gradle.log"
export GRADLEW="$WORK/bin/gradlew"
export CHANGELOG="$WORK/CHANGELOG.md"
export PATH="$WORK/bin:$PATH"
mkdir -p "$WORK/bin" "$GH_STATE" "$MAVEN_STATE"
: > "$GRADLE_LOG"

cat > "$WORK/bin/gh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
[ "$1" = "release" ] || exit 2
action="$2"
tag="$3"
shift 3
dir="$GH_STATE/$tag"
case "$action" in
  view)
    [ -d "$dir" ] || exit 1
    if [ "${1:-}" = "--json" ]; then
      for file in "$dir/assets"/*; do
        [ -e "$file" ] || continue
        name="$(basename "$file")"
        case "${4:-}" in
          *'state == "uploaded"'*) [ ! -e "$dir/incomplete/$name" ] || continue ;;
        esac
        echo "$name"
      done
    fi
    ;;
  create)
    mkdir -p "$dir/assets"
    count=0
    while [ $# -gt 0 ]; do
      case "$1" in
        --target) echo "$2" > "$dir/target"; shift 2 ;;
        --title | --notes-file) shift 2 ;;
        *)
          if [ -n "${GH_FAIL_AFTER:-}" ] && [ "$count" -ge "$GH_FAIL_AFTER" ]; then
            echo "stub gh: upload failed" >&2
            exit 1
          fi
          cp "$1" "$dir/assets/"
          count=$((count + 1))
          shift
          ;;
      esac
    done
    ;;
  upload)
    [ -d "$dir" ] || exit 1
    clobber=false
    for file in "$@"; do
      [ "$file" != "--clobber" ] || clobber=true
    done
    for file in "$@"; do
      [ "$file" != "--clobber" ] || continue
      name="$(basename "$file")"
      if [ -e "$dir/assets/$name" ] && [ "$clobber" != "true" ]; then
        echo "stub gh: asset already exists: $name" >&2
        exit 1
      fi
      cp "$file" "$dir/assets/"
      rm -f "$dir/incomplete/$name"
      echo "$name" >> "$GH_STATE/uploads.log"
    done
    ;;
  *) exit 2 ;;
esac
STUB

cat > "$WORK/bin/curl" <<'STUB'
#!/usr/bin/env bash
url="${!#}"
if [ -f "$MAVEN_STATE/${url#"$MAVEN_BASE"/}" ]; then
  printf 200
else
  printf 404
fi
STUB

cat > "$WORK/bin/gradlew" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
module="${1#:}"
module="${module%%:*}"
if [ "${GRADLE_FAIL_MODULE:-}" = "$module" ]; then
  echo "stub gradlew: deploy of $module failed" >&2
  exit 1
fi
echo "$module" >> "$GRADLE_LOG"
dir="$MAVEN_STATE/so/alaz/conduit/$module/$STUB_VERSION"
mkdir -p "$dir"
case "$STUB_VERSION" in
  *SNAPSHOT)
    stamped="${STUB_VERSION%SNAPSHOT}20260101.000000-1"
    touch "$dir/maven-metadata.xml" "$dir/$module-$stamped.pom" "$dir/$module-$stamped.jar"
    ;;
  *) touch "$dir/$module-$STUB_VERSION.pom" "$dir/$module-$STUB_VERSION.jar" ;;
esac
STUB
chmod +x "$WORK/bin/gh" "$WORK/bin/curl" "$WORK/bin/gradlew"
export STUB_VERSION="$VERSION"

pass() {
  echo "ok: $1"
}

fail() {
  echo "FAILED: $1" >&2
  exit 1
}

expect_failure() {
  local label="$1"
  shift
  if "$@" >/dev/null 2>&1; then
    fail "$label"
  fi
  pass "$label"
}

make_jar() {
  local target="$1" content="$WORK/jar-content"
  shift
  rm -rf "$content"
  mkdir -p "$content"
  local entry
  for entry in "$@"; do
    mkdir -p "$content/$(dirname "$entry")"
    echo "$entry" > "$content/$entry"
  done
  mkdir -p "$(dirname "$target")"
  rm -f "$target"
  (cd "$content" && zip -rq "$target" .)
}

TREE="$WORK/tree"
make_jar "$TREE/conduit-core/build/libs/conduit-core-${VERSION}.jar" paper-plugin.yml so/alaz/conduit/api/Conduit.class
make_jar "$TREE/conduit-core/build/libs/conduit-core-${VERSION}-javadoc.jar" index.html
make_jar "$TREE/conduit-api/build/libs/conduit-api-${VERSION}.jar" so/alaz/conduit/api/Conduit.class
make_jar "$TREE/conduit-api/build/libs/conduit-api-${VERSION}-javadoc.jar" index.html
make_jar "$TREE/bridges/bridge-essentialsx/build/libs/bridge-essentialsx-${VERSION}.jar" \
  paper-plugin.yml so/alaz/conduit/bridge/essentialsx/EssentialsXEconomy.class
make_jar "$TREE/bridges/bridge-playerpoints/build/libs/bridge-playerpoints-${VERSION}.jar" \
  paper-plugin.yml so/alaz/conduit/bridge/playerpoints/PlayerPointsEconomy.class
mkdir -p "$TREE/conduit-core/build/docs/javadoc" "$TREE/conduit-api/build/docs/javadoc"
echo index > "$TREE/conduit-core/build/docs/javadoc/index.html"
echo index > "$TREE/conduit-api/build/docs/javadoc/index.html"
cd "$TREE"

EXPECTED="$(bash "$SCRIPT" assets "$VERSION")"
[ "$(wc -l <<< "$EXPECTED")" -eq 8 ] || fail "asset list has 8 names"
grep -qx "conduit-bridge-essentialsx-${VERSION}.jar" <<< "$EXPECTED" || fail "asset list names the EssentialsX bridge"
grep -qx "conduit-bridge-playerpoints-${VERSION}.jar" <<< "$EXPECTED" || fail "asset list names the PlayerPoints bridge"
pass "asset list has 8 names including both bridge jars"

bash "$SCRIPT" stage "$VERSION" staged
[ "$(ls -1 staged | LC_ALL=C sort)" = "$(LC_ALL=C sort <<< "$EXPECTED")" ] || fail "dry run stages the full asset list"
pass "dry run stages the full asset list"

bash "$SCRIPT" inspect "$VERSION" staged >/dev/null
pass "bridge jars pass the inspection"

cp -r staged tampered
make_jar "$TREE/tampered/conduit-bridge-essentialsx-${VERSION}.jar" paper-plugin.yml so/alaz/conduit/api/Conduit.class
expect_failure "inspection rejects a bridge jar that bundles the API" bash "$SCRIPT" inspect "$VERSION" tampered

cp -r staged short
rm "short/conduit-bridge-playerpoints-${VERSION}.jar"
expect_failure "a missing staged asset is rejected" bash "$SCRIPT" verify-staged "$VERSION" short

cp -r staged extra
touch "extra/unexpected.jar"
expect_failure "an unexpected staged file is rejected" bash "$SCRIPT" verify-staged "$VERSION" extra

echo notes > "$WORK/notes.md"
[ "$(bash "$SCRIPT" missing-assets "$VERSION" "$TAG")" = "$EXPECTED" ] || fail "no release means every asset is missing"
pass "no release means every asset is missing"

GH_FAIL_AFTER=5 expect_failure "a release interrupted after 5 assets fails the run" \
  bash "$SCRIPT" publish-release "$VERSION" "$TAG" "$SHA" staged "$WORK/notes.md"
[ "$(bash "$SCRIPT" missing-assets "$VERSION" "$TAG" | wc -l)" -eq 3 ] || fail "5 of 8 assets leave 3 missing"
pass "a release holding 5 of 8 assets is reported incomplete"

bash "$SCRIPT" publish-release "$VERSION" "$TAG" "$SHA" staged "$WORK/notes.md"
[ -z "$(bash "$SCRIPT" missing-assets "$VERSION" "$TAG")" ] || fail "rerun completes the release"
pass "rerun completes the interrupted release"
[ "$(cat "$GH_STATE/$TAG/target")" = "$SHA" ] || fail "release is created with --target"
pass "release is created with --target set to the built SHA"

: > "$GH_STATE/uploads.log"
bash "$SCRIPT" publish-release "$VERSION" "$TAG" "$SHA" staged "$WORK/notes.md" >/dev/null
[ ! -s "$GH_STATE/uploads.log" ] || fail "a complete release is not uploaded again"
pass "a rerun against a complete release uploads nothing"

rm "$GH_STATE/$TAG/assets/conduit-api-${VERSION}.jar"
bash "$SCRIPT" publish-release "$VERSION" "$TAG" "$SHA" staged "$WORK/notes.md"
[ "$(cat "$GH_STATE/uploads.log")" = "conduit-api-${VERSION}.jar" ] || fail "rerun uploads only the missing asset"
pass "a rerun with one asset missing uploads exactly that asset"

: > "$GH_STATE/uploads.log"
mkdir -p "$GH_STATE/$TAG/incomplete"
touch "$GH_STATE/$TAG/incomplete/conduit-${VERSION}.jar"
[ "$(bash "$SCRIPT" missing-assets "$VERSION" "$TAG")" = "conduit-${VERSION}.jar" ] \
  || fail "an asset that is not in state uploaded is reported missing"
pass "an asset that is not in state uploaded is reported missing"
bash "$SCRIPT" publish-release "$VERSION" "$TAG" "$SHA" staged "$WORK/notes.md"
[ "$(cat "$GH_STATE/uploads.log")" = "conduit-${VERSION}.jar" ] || fail "rerun replaces only the incomplete asset"
[ -z "$(bash "$SCRIPT" missing-assets "$VERSION" "$TAG")" ] || fail "rerun completes a release with an incomplete asset"
pass "a rerun replaces only the incomplete asset and completes"

[ "$(bash "$SCRIPT" missing-modules "$VERSION" | tr '\n' ' ')" = "conduit-api conduit-test-fixtures " ] \
  || fail "both Maven modules start missing"
GRADLE_FAIL_MODULE=conduit-test-fixtures expect_failure "a failed fixtures deploy fails the run" \
  bash "$SCRIPT" publish-modules "$VERSION"
[ "$(bash "$SCRIPT" missing-modules "$VERSION")" = "conduit-test-fixtures" ] || fail "only the fixtures remain missing"
pass "after a partial Maven publish only conduit-test-fixtures is missing"

bash "$SCRIPT" publish-modules "$VERSION"
[ "$(tr '\n' ' ' < "$GRADLE_LOG")" = "conduit-api conduit-test-fixtures " ] || fail "rerun deploys only the missing module"
[ -z "$(bash "$SCRIPT" missing-modules "$VERSION")" ] || fail "rerun completes the Maven publish"
pass "rerun deploys only the missing module and completes"

bash "$SCRIPT" publish-modules "$VERSION" >/dev/null
[ "$(wc -l < "$GRADLE_LOG")" -eq 2 ] || fail "a complete publish is not repeated"
pass "a complete Maven publish is not repeated"

SNAPSHOT="${VERSION}-SNAPSHOT"
[ "$(env -u MAVEN_BASE bash "$SCRIPT" maven-base "$SNAPSHOT")" = "https://repo.alaz.so/snapshots" ] \
  || fail "a snapshot version resolves to the snapshots repository"
[ "$(env -u MAVEN_BASE bash "$SCRIPT" maven-base "$VERSION")" = "https://repo.alaz.so/releases" ] \
  || fail "a release version resolves to the releases repository"
pass "the Maven repository follows the version"

: > "$GRADLE_LOG"
STUB_VERSION="$SNAPSHOT" bash "$SCRIPT" publish-modules "$SNAPSHOT"
[ -z "$(bash "$SCRIPT" missing-modules "$SNAPSHOT")" ] || fail "a snapshot publish is seen as complete"
STUB_VERSION="$SNAPSHOT" bash "$SCRIPT" publish-modules "$SNAPSHOT" >/dev/null
[ "$(wc -l < "$GRADLE_LOG")" -eq 2 ] || fail "a complete snapshot publish is not repeated"
pass "a snapshot publish completes and is not repeated"

cat > "$CHANGELOG" <<EOF
# Changelog

## [Unreleased]

### Added

- Unreleased entry.

## [${VERSION}0] - 2026-03-01

### Added

- Entry of ${VERSION}0.

## [1${VERSION}] - 2026-02-01

### Added

- Entry of 1${VERSION}.

## [${SNAPSHOT}] - 2026-01-03

### Added

- Snapshot entry.

## [9x9x9] - 2026-01-02

### Added

- Entry of 9x9x9.

## [${VERSION}] - 2026-01-02


### Added

- First entry.
- Second entry.

### Fixed

- Fixed entry.


## [9.9.8] - 2026-01-01

### Changed

## Older releases

- Entry under a heading without brackets.

## [9.9.7] - 2025-12-31

### Fixed

- Entry of the last section.

[Unreleased]: https://example.invalid/compare/v${VERSION}...HEAD
[${VERSION}]: https://example.invalid/compare/v9.9.8...v${VERSION}
EOF

EXPECTED_SECTION="### Added

- First entry.
- Second entry.

### Fixed

- Fixed entry."
[ "$(bash "$SCRIPT" changelog "$VERSION")" = "$EXPECTED_SECTION" ] || fail "changelog section is extracted exactly"
[ "$(bash "$SCRIPT" changelog "$VERSION" | sed -n '1p')" = "### Added" ] || fail "changelog section has no leading blank line"
pass "changelog section is extracted exactly"

[ "$(bash "$SCRIPT" changelog "${VERSION}0")" = "### Added

- Entry of ${VERSION}0." ] || fail "a version with a longer last number has its own section"
[ "$(bash "$SCRIPT" changelog "1${VERSION}")" = "### Added

- Entry of 1${VERSION}." ] || fail "a version with a longer first number has its own section"
pass "neighbouring versions ${VERSION}0 and 1${VERSION} are not matched as ${VERSION}"

[ "$(bash "$SCRIPT" changelog 9.9.7)" = "### Fixed

- Entry of the last section." ] || fail "the last section stops before the link reference definitions"
pass "the last section stops before the link reference definitions"

expect_failure "a missing changelog section fails" bash "$SCRIPT" changelog 1.2.3
expect_failure "a changelog section that ends at a heading without brackets has no entries and fails" bash "$SCRIPT" changelog 9.9.8
expect_failure "a missing changelog file fails" env CHANGELOG="$WORK/absent.md" bash "$SCRIPT" changelog "$VERSION"

cd "$REPO_ROOT"
expect_failure "notes fail without a changelog section" bash "$SCRIPT" notes 1.2.3
expect_failure "notes fail without a changelog file" env CHANGELOG="$WORK/absent.md" bash "$SCRIPT" notes "$VERSION"

NOTES="$(bash "$SCRIPT" notes "$VERSION")"
EXPECTED_CHANGES="### Changes

#### Added

- First entry.
- Second entry.

#### Fixed

- Fixed entry.

### Artifacts"
[ "$(sed -n '/^### Changes$/,/^### Artifacts$/p' <<< "$NOTES")" = "$EXPECTED_CHANGES" ] \
  || fail "notes carry the changelog section with demoted headings"
[ "$(sed -n '5p' <<< "$NOTES")" = "### Changes" ] || fail "the changes follow the first paragraph of the notes"
if grep -q "example.invalid" <<< "$(bash "$SCRIPT" notes 9.9.7)"; then
  fail "notes of the last section leave out the link reference definitions"
fi
pass "notes carry the changelog section with demoted headings"
grep -q "conduit-bridge-essentialsx-${VERSION}.jar" <<< "$NOTES" || fail "notes list the EssentialsX bridge"
grep -q "conduit-bridge-playerpoints-${VERSION}.jar" <<< "$NOTES" || fail "notes list the PlayerPoints bridge"
grep -q "folia-supported: false" <<< "$NOTES" || fail "notes carry the EssentialsX Folia flag"
grep -q "conduit-test-fixtures:${VERSION}" <<< "$NOTES" || fail "notes name the fixtures coordinate"
grep -q "Neither Conduit nor a bridge has been run on a Folia server" <<< "$NOTES" \
  || fail "notes state that nothing has been run on Folia"
grep -q "$(env -u MAVEN_BASE bash "$SCRIPT" maven-base "$VERSION")" <<< "$(env -u MAVEN_BASE bash "$SCRIPT" notes "$VERSION")" \
  || fail "notes name the releases repository for a release version"
grep -q "https://repo.alaz.so/snapshots" <<< "$(env -u MAVEN_BASE bash "$SCRIPT" notes "$SNAPSHOT")" \
  || fail "notes name the snapshots repository for a snapshot version"
pass "release notes list both bridges and the Maven coordinates"

echo "release self-test passed"
