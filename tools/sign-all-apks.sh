#!/usr/bin/env bash
# Sign the release APKs of every ThothTerm Linux edition in one go, asking for
# the signing password once (see docs/RELEASE_SIGNING.md).
#
#   tools/sign-all-apks.sh [--out DIR] [EDITION...]
#   EDITION: trixie rolling security resolute (default: all four)
#
# Build first, from a clean checkout of the release commit:
#   ./gradlew --no-build-cache :garden-debian:assembleFdroidRelease \
#       :garden-arch:assembleFdroidRelease :garden-security:assembleFdroidRelease \
#       :term-ubuntu:assembleFdroidRelease
#
# Each edition is signed by tools/sign-apk.sh with its own existing keystore
# from $THOTHTERM_SECURE_DIR (default ~/secure); no key is ever created here.
# The password is read from the terminal without echo, kept in one shell
# variable, and handed to each apksigner run on a pipe (file descriptor 3):
# never an argument, an environment variable, a file or a log line. If an
# edition's keystore does not open with it, that edition fails and is
# reported; sign it alone with tools/sign-apk.sh and its own password.
#
# The unsigned APKs are copied, never changed. The signed APKs keep the
# unsigned build's zip alignment: F-Droid's Binaries check compares them with
# its own reproducible build, and re-running zipalign would break that match,
# so sign-apk.sh checks the alignment and refuses a misaligned input instead.
#
# Output (default build/release/signed-<UTC time>/, git-ignored):
#   <edition>/<signed APK named as F-Droid's Binaries URL expects>
#   <edition>/<unsigned reference APK>
#   SHA256SUMS, RELEASE-MANIFEST.md
# Exits nonzero if any edition fails to sign or verify.
set -euo pipefail
set +x
umask 077

die() { echo "sign-all-apks: $*" >&2; exit 1; }

repo=$(cd "$(dirname "$0")/.." && pwd)
out=""
editions=()
while [ $# -gt 0 ]; do
    case "$1" in
        --out) [ $# -ge 2 ] || die "--out needs a directory"; out=$2; shift 2 ;;
        -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
        trixie|rolling|security|resolute) editions+=("$1"); shift ;;
        *) die "unknown argument '$1'" ;;
    esac
done
[ ${#editions[@]} -gt 0 ] || editions=(trixie rolling security resolute)
[ -n "$out" ] || out="$repo/build/release/signed-$(date -u +%Y%m%dT%H%M%SZ)"
[ ! -e "$out" ] || die "$out exists; refusing to overwrite it"

if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/jdk21/bin/java" ]; then export JAVA_HOME="$HOME/jdk21"; fi
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
bt=$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/* 2>/dev/null | sort -V | tail -1)
[ -x "$bt/apksigner" ] && [ -x "$bt/aapt2" ] || die "no apksigner/aapt2 in ${bt:-the Android SDK}"

# edition -> module | application label | signed name | unsigned name (%v = versionName)
spec() {
    case "$1" in
        trixie)   echo "garden-debian|ThothTerm • ThothDock|ThothTerm-ThothDock-v%v.apk|ThothTerm-ThothDock-v%v-unsigned-reference.apk" ;;
        rolling)  echo "garden-arch|ThothTerm Rolling|ThothTerm-Rolling-v%v-fdroid-release.apk|ThothTerm-Rolling-v%v-fdroid-release-unsigned.apk" ;;
        security) echo "garden-security|ThothTerm Security|ThothTerm-Security-v%v-fdroid-release.apk|ThothTerm-Security-v%v-fdroid-release-unsigned.apk" ;;
        resolute) echo "term-ubuntu|ThothTerm Resolute|ThothTerm-Resolute-v%v.apk|ThothTerm-Resolute-v%v-fdroid-release-unsigned.apk" ;;
    esac
}

badging_field() { # badging_field <apk> <field>
    # The whole output first: "| head -1" would end aapt2 with SIGPIPE, fatal under pipefail.
    local badging
    badging=$("$bt/aapt2" dump badging "$1" 2>/dev/null) || return 0
    badging=${badging%%$'\n'*}
    sed -n "s/.* $2='\([^']*\)'.*/\1/p" <<< "$badging"
}

# Check every input before asking for anything.
declare -A unsigned_apk version_name version_code package_id
for ed in "${editions[@]}"; do
    IFS='|' read -r module _ _ _ <<< "$(spec "$ed")"
    apk="$repo/$module/build/outputs/apk/fdroid/release/$module-fdroid-release-unsigned.apk"
    [ -f "$apk" ] || die "$ed: no unsigned release APK at $apk (build it first)"
    unsigned_apk[$ed]=$apk
    package_id[$ed]=$(badging_field "$apk" name)
    version_name[$ed]=$(badging_field "$apk" versionName)
    version_code[$ed]=$(badging_field "$apk" versionCode)
    [ -n "${package_id[$ed]}" ] && [ -n "${version_name[$ed]}" ] || die "$ed: cannot read $apk"
    echo "$ed: ${package_id[$ed]} ${version_name[$ed]} (${version_code[$ed]})"
done

[ -t 0 ] || [ -r /dev/tty ] || die "needs a terminal to ask for the password"
pw=""
trap 'pw=""; unset pw' EXIT
IFS= read -rs -p "Signing password (asked once, used for: ${editions[*]}): " pw < /dev/tty
echo
[ -n "$pw" ] || die "empty password"

mkdir -p "$out"
failed=()
for ed in "${editions[@]}"; do
    IFS='|' read -r module label signed_name unsigned_name <<< "$(spec "$ed")"
    v=${version_name[$ed]}
    dir="$out/$ed"
    mkdir -p "$dir"
    signed="$dir/${signed_name//%v/$v}"
    reference="$dir/${unsigned_name//%v/$v}"
    cp -p "${unsigned_apk[$ed]}" "$reference"
    echo "== $ed"
    if THOTHTERM_KS_PASS_FD=3 "$repo/tools/sign-apk.sh" "$ed" "$reference" "$signed" \
            3< <(printf '%s\n' "$pw"); then
        echo "$ed: signed and verified"
    else
        echo "$ed: FAILED (if this keystore has its own password: tools/sign-apk.sh $ed \"$reference\" <signed.apk>)" >&2
        failed+=("$ed")
    fi
done
pw=""

{
    echo "# ThothTerm release manifest"
    echo
    echo "Signed $(date -u +%Y-%m-%dT%H:%M:%SZ) from commit $(git -C "$repo" rev-parse HEAD 2>/dev/null || echo unknown)$(git -C "$repo" diff --quiet 2>/dev/null || echo ' (worktree had changes)')."
    echo
    echo "| Application | Package ID | Version name | Version code | APK | Size (bytes) | SHA-256 | Signing certificate SHA-256 | Verification |"
    echo "|---|---|---|---|---|---|---|---|---|"
} > "$out/RELEASE-MANIFEST.md"
: > "$out/SHA256SUMS"
for ed in "${editions[@]}"; do
    IFS='|' read -r module label signed_name unsigned_name <<< "$(spec "$ed")"
    v=${version_name[$ed]}
    for f in "$out/$ed/${signed_name//%v/$v}" "$out/$ed/${unsigned_name//%v/$v}"; do
        [ -f "$f" ] || continue
        sum=$(sha256sum "$f" | cut -d' ' -f1)
        echo "$sum  $ed/$(basename "$f")" >> "$out/SHA256SUMS"
        if [ "$f" = "$out/$ed/${signed_name//%v/$v}" ]; then
            cert=$("$bt/apksigner" verify --print-certs "$f" 2>/dev/null \
                | awk -F': ' '/certificate SHA-256 digest/{print $NF; exit}') || cert=""
            status=FAIL
            "$bt/apksigner" verify "$f" >/dev/null 2>&1 && [ -n "$cert" ] && status=PASS
        else
            cert="(unsigned reference)"; status="-"
        fi
        echo "| $label | ${package_id[$ed]} | $v | ${version_code[$ed]} | $(basename "$f") | $(stat -c %s "$f") | \`$sum\` | \`$cert\` | $status |" \
            >> "$out/RELEASE-MANIFEST.md"
    done
    if [[ " ${failed[*]} " == *" $ed "* ]]; then
        echo "| $label | ${package_id[$ed]} | $v | ${version_code[$ed]} | (not signed) | - | - | - | FAIL |" >> "$out/RELEASE-MANIFEST.md"
    fi
done

echo
echo "Output: $out"
cat "$out/SHA256SUMS"
if [ ${#failed[@]} -gt 0 ]; then
    echo "sign-all-apks: FAILED for: ${failed[*]}" >&2
    exit 1
fi
echo "All ${#editions[@]} editions signed and verified."
