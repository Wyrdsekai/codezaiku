#!/bin/sh
# CodeZaiku one-line installer.
#
#   curl -fsSL https://codezaiku.org/install | sh
#
# Downloads the release tarball from GitHub, VERIFIES it against the release's own SHA256SUMS, and
# installs it. Only this script comes from wherever you fetched it — the artifact and the checksums
# both come from the same GitHub release, so this script cannot hand you a payload those checksums
# do not match. If you would rather read before running, that is the right instinct: fetch it,
# read it, then run it.
#
#   CODEZAIKU_VERSION=0.1.0   install a specific release instead of the latest
#   CODEZAIKU_PREFIX=~/.local where to install (default ~/.local, or /usr/local when run as root)
set -eu

REPO="Wyrdsekai/codezaiku"
BASE="${CODEZAIKU_DOWNLOAD_BASE:-}"          # test hook; empty means GitHub
PREFIX="${CODEZAIKU_PREFIX:-}"
[ -n "$PREFIX" ] || { [ "$(id -u)" = "0" ] && PREFIX=/usr/local || PREFIX="$HOME/.local"; }

die() { printf 'codezaiku: %s\n' "$*" >&2; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

# A JRE is the one thing not bundled. Say so before downloading 23MB someone cannot run — and on a
# machine with apt, point at the .deb rather than leaving someone to go and find a JDK: it declares a
# JRE dependency, so apt installs one. Otherwise the path we RECOMMEND is the one that stops dead on
# a bare Debian box while a path we mention in passing would have worked.
# Java 21 or newer on the machine gets the small tarball. Without it — or with CODEZAIKU_RUNTIME=1 — the build for
# this platform that carries its own Java runtime is installed instead (Linux and macOS, x64 and arm64), when the
# release has one.
java_ok() { have java || return 1; JV=$(java -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/'); [ "${JV:-0}" -ge 21 ] 2>/dev/null; }
platform() { case "$(uname -s)-$(uname -m)" in
    Linux-x86_64) echo linux-x64 ;; Linux-aarch64|Linux-arm64) echo linux-arm64 ;; Darwin-arm64) echo macos-arm64 ;; Darwin-x86_64) echo macos-x64 ;; *) echo "" ;; esac; }
no_java() {
    if ! have java; then
        if have apt; then
            die "java not found — CodeZaiku needs a JRE or JDK 21 or newer.
  On Debian or Ubuntu the .deb is easier: it declares a JRE dependency, so apt installs one for you.
      https://github.com/$REPO/releases/latest  ->  codezaiku_<version>_all.deb
      sudo apt install ./codezaiku_<version>_all.deb
  Or install a JRE first (sudo apt install default-jre-headless) and re-run this."
        fi
        die "java not found — CodeZaiku needs a JRE or JDK 21 or newer on PATH"
    fi
    die "java ${JV:-?} found — CodeZaiku needs 21 or newer"
}
RUNTIME=""
if [ -n "${CODEZAIKU_RUNTIME:-}" ] || ! java_ok; then
    RUNTIME=$(platform)
    [ -n "$RUNTIME" ] || no_java
fi
have curl || die "curl not found"
have tar  || die "tar not found"

VER="${CODEZAIKU_VERSION:-}"
if [ -z "$VER" ] && [ -z "$BASE" ]; then
    VER=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
          | sed -n 's/.*"tag_name": *"v\{0,1\}\([^"]*\)".*/\1/p' | head -1)
    [ -n "$VER" ] || die "could not determine the latest release — set CODEZAIKU_VERSION"
fi
[ -n "$BASE" ] || BASE="https://github.com/$REPO/releases/download/v$VER"

TAR="codezaiku-$VER.tar.gz"
if [ -n "$RUNTIME" ]; then
    TAR="codezaiku-$VER-$RUNTIME.tar.gz"
    printf 'codezaiku: installing the %s build, which carries its own Java runtime\n' "$RUNTIME"
fi
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT INT TERM

printf 'codezaiku: downloading %s\n' "$TAR"
curl -fsSL "$BASE/$TAR" -o "$TMP/$TAR" || {
    [ -n "$RUNTIME" ] && { printf 'codezaiku: this release has no build with its own runtime for %s (%s)\n' "$RUNTIME" "$BASE/$TAR" >&2; no_java; }
    die "download failed: $BASE/$TAR"; }
curl -fsSL "$BASE/SHA256SUMS" -o "$TMP/SHA256SUMS" || die "no SHA256SUMS in the release — refusing to install unverified"

# Verify against the release's own checksums. An artifact that does not match is not installed:
# a partial download and a substituted one look identical until you check.
EXPECT=$(sed -n "s/^\([0-9a-f]\{64\}\)  *\.\{0,1\}\/\{0,1\}$TAR\$/\1/p" "$TMP/SHA256SUMS" | head -1)
[ -n "$EXPECT" ] || die "$TAR is not listed in SHA256SUMS"
if have sha256sum; then ACTUAL=$(sha256sum "$TMP/$TAR" | cut -d' ' -f1)
elif have shasum;   then ACTUAL=$(shasum -a 256 "$TMP/$TAR" | cut -d' ' -f1)
else die "no sha256sum or shasum — cannot verify the download"; fi
[ "$EXPECT" = "$ACTUAL" ] || die "checksum mismatch for $TAR — refusing to install
  expected $EXPECT
  got      $ACTUAL"
printf 'codezaiku: checksum verified\n'

LIBDIR="$PREFIX/share/codezaiku"
BINLINK="$PREFIX/bin/codezaiku"
mkdir -p "$PREFIX/bin" "$LIBDIR/versions"

# The release goes in beside any version installed before, in versions/<version>, and the link `current` names it; the
# launcher in $LIBDIR/bin runs the version `current` names. A CodeZaiku running now keeps its own files to its end, and
# CodeZaiku's own updates install the same way. Unpacked inside $LIBDIR so the move into versions/ is one rename.
PART="$LIBDIR/.install-$$"
rm -rf "$PART"; mkdir -p "$PART"
trap 'rm -rf "$TMP" "$PART"' EXIT INT TERM
tar xzf "$TMP/$TAR" -C "$PART"
rm -rf "$LIBDIR/versions/$VER"
mv "$PART/codezaiku" "$LIBDIR/versions/$VER"
: > "$LIBDIR/versions/$VER/.in-use"
rm -rf "$PART" "$LIBDIR/.installed-by"
ln -s "versions/$VER" "$LIBDIR/.current-$$"
# one rename over the old link: GNU mv -T, BSD mv -h; else ln -sfn
mv -T "$LIBDIR/.current-$$" "$LIBDIR/current" 2>/dev/null || mv -h "$LIBDIR/.current-$$" "$LIBDIR/current" 2>/dev/null \
    || { rm -f "$LIBDIR/.current-$$"; ln -sfn "versions/$VER" "$LIBDIR/current"; }
mkdir -p "$LIBDIR/bin"
cat > "$LIBDIR/bin/.codezaiku-$$" <<'LAUNCHER'
#!/bin/sh
# CodeZaiku: runs the version that 'current' points at. An update installs a new version beside it in versions/ and moves the pointer.
p=$0
while [ -h "$p" ]; do l=$(ls -ld "$p"); t=${l#*' -> '}; case $t in /*) p=$t ;; *) p=$(dirname "$p")/$t ;; esac; done
root=$(cd "$(dirname "$p")/.." && pwd -P) || exit 1
exec "$root/current/bin/codezaiku" "$@"
LAUNCHER
chmod +x "$LIBDIR/bin/.codezaiku-$$"
mv -f "$LIBDIR/bin/.codezaiku-$$" "$LIBDIR/bin/codezaiku"
# An install of the old layout (bin/ and lib/ at $LIBDIR) keeps its other files until CodeZaiku's next update removes
# them, once nothing runs from them.

# A wrapper, never a symlink: MSYS on Windows copies instead of linking, and the launcher derives
# its own location from $0 — a copy resolves to the wrong directory and fails at runtime.
printf '#!/bin/sh\nexec "%s/bin/codezaiku" "$@"\n' "$LIBDIR" > "$BINLINK"
chmod +x "$BINLINK"

printf 'codezaiku: installed %s\n' "$BINLINK"
case ":$PATH:" in
    *":$PREFIX/bin:"*) ;;
    *) printf 'codezaiku: %s is not on your PATH — add it:\n      export PATH="%s/bin:$PATH"\n' \
              "$PREFIX/bin" "$PREFIX" ;;
esac
printf '\nCodeZaiku updates itself: once a day it looks for a new release, installs it beside the version that runs,\nand the next start runs it. To turn this off: codezaiku update auto off\n'
# DO_NOT_TRACK on the install command: the install count is off before the program makes its first check (0.3.26)
case "${DO_NOT_TRACK:-}" in
    ""|0) ;;
    *) "$BINLINK" config set install_count off >/dev/null \
         || printf 'codezaiku: DO_NOT_TRACK is set, but the install count could not be turned off here. Run: codezaiku config set install_count off\n' ;;
esac

# what the program's check for a newer version sends, and why: said here, and by the program itself before it sends anything (0.3.26)
cat <<'NOTICE'

CodeZaiku checks codezaiku.org for a newer version once a day (sooner only to try again after a check that
failed), and when you run codezaiku update. The check sends the version you run and your system (such as Linux
on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as well. When
CodeZaiku is installed, when it updates, and once a month after that, the check to codezaiku.org also sends a
random id made for this install, at most once a day. The site notes the country the request came from and keeps
it with the id. It does not keep your IP address: the web server's log holds a shortened address, enough for the
country, for 14 days. We count installs in use by version, system and country to know which versions and systems
to keep supporting and how fast a fix reaches people. Nothing of your projects, your models or your jobs is sent.
To turn the count off: codezaiku config set install_count off (or set DO_NOT_TRACK=1).
What is kept, and for how long: https://codezaiku.org/privacy.html
NOTICE
printf '\nnext:  codezaiku setup       # the model, web search and your editor'"'"'s agent, in a few questions\n'
