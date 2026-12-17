#!/usr/bin/env bash
# Build every release artifact and its checksums, from this tree, on this machine.
#
#   scripts/release-build.sh   -> dist/codezaiku-<version>.tar.gz, the five builds with their own Java runtime,
#                                 dist/codezaiku_<version>_all.deb, dist/SHA256SUMS
#
# The version is the one in build.gradle.kts, and the npm launcher (npm/package.json), the registry entry (server.json) and
# the assistants' plugin (plugins/codezaiku/.claude-plugin/plugin.json) must name the same one: they move together, and the release
# workflow checks the first two against the tag.
# CI signs what is published; it builds nothing (see .github/workflows/release.yml and docs/RELEASING.md).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
# the release build runs what it built (model serve check): no install in use, never counted
export DO_NOT_TRACK=1
VER="$(sed -n 's/^ *version = "\(.*\)"/\1/p' build.gradle.kts | head -1)"
[[ -n "$VER" ]] || { echo "no version in build.gradle.kts" >&2; exit 1; }
[[ "$VER" != *-SNAPSHOT ]] || { echo "version $VER is a snapshot; a release is not" >&2; exit 1; }
for f in npm/package.json server.json plugins/codezaiku/.claude-plugin/plugin.json; do
    V=$(python3 -c "import json; print(json.load(open('$f'))['version'])")
    [[ "${V%%-*}" == "$VER" ]] || { echo "$f says $V, build.gradle.kts says $VER — bump them together" >&2; exit 1; }   # an npm-only suffix (0.1.6-1) is allowed
done
SRC_V=$(grep -o 'VERSION = "[0-9.]*"' core/src/main/java/org/codezaiku/FamiliarMain.java | grep -o '[0-9.]*')
[[ "$SRC_V" == "$VER" ]] || { echo "FamiliarMain.VERSION is $SRC_V, build.gradle.kts says $VER — bump them together" >&2; exit 1; }
# the project's public key for its signed messages (Notice.PUBLIC_KEY): a release with the placeholder could read no message ever
KEY=$(sed -n 's/^ *static final String PUBLIC_KEY = "\(.*\)";/\1/p' core/src/main/java/org/codezaiku/Notice.java)
[[ -n "$KEY" && "$KEY" != PLACEHOLDER* ]] || { echo "Notice.PUBLIC_KEY is the placeholder: write the project's key there first (ResearchZosho's scripts/site/write-notice --program codezaiku key)" >&2; exit 1; }
python3 -c "import base64,sys; sys.exit(0 if len(base64.b64decode('$KEY', validate=True)) == 44 else 1)" 2>/dev/null \
    || { echo "Notice.PUBLIC_KEY is not the base64 of a 44-byte Ed25519 public key" >&2; exit 1; }
# the site's answer to every install's day's check, site/v1/latest = {"latest":"<version>"}: refused when the front page or the download
# page names another version, or none, since the three go up together and the file must not say a release the pages do not
python3 - "$VER" <<'PY' || exit 1
import json, re, sys
ver = sys.argv[1]
said = [re.compile(p) for p in (r"Current release: <strong>(\d+\.\d+\.\d+)</strong>", r"CodeZaiku (\d+\.\d+\.\d+)", r"/releases/download/v(\d+\.\d+\.\d+)/")]
for page in ("site/index.html", "site/download/index.html"):
    seen = {m.group(1) for p in said for m in p.finditer(open(page, encoding="utf-8").read())}
    if seen != {ver}:
        sys.exit("site/v1/latest was not written: %s names %s, the release is %s" % (page, ", ".join(sorted(seen)) or "no version", ver))
open("site/v1/latest", "w").write(json.dumps({"latest": ver}, separators=(",", ":")) + "\n")
print("site/v1/latest says", ver)
PY
./gradlew -q :core:installDist
# every model row and pinned build the on-demand install would fetch must still resolve (a row went 404 upstream once, 2026-09-12)
core/build/install/codezaiku/bin/codezaiku model serve check
rm -rf dist && mkdir -p dist
tar czf "dist/codezaiku-$VER.tar.gz" -C core/build/install codezaiku
# the builds with their own Java runtime, one per platform, from the tarball just made (scripts/package-runtime.sh)
scripts/package-runtime.sh dist "$VER"
CODEZAIKU_VERSION="$VER" bash packaging/deb/build-deb.sh
cp "build/deb/codezaiku_${VER}_all.deb" dist/
( cd dist && sha256sum codezaiku-*.tar.gz codezaiku_*_all.deb > SHA256SUMS )   # bare names: the workflow looks each asset up by name
ls -l dist
echo "publish: gh release create v$VER dist/codezaiku-*.tar.gz dist/codezaiku_${VER}_all.deb dist/SHA256SUMS --repo Wyrdsekai/codezaiku --title v$VER --notes-file <notes>"
