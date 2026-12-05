#!/usr/bin/env bash
# Sign an unsigned ThothTerm release APK with the edition's release key, for
# GitHub releases and F-Droid's Binaries (see docs/RELEASE_SIGNING.md).
#
#   tools/sign-apk.sh EDITION UNSIGNED.apk SIGNED.apk
#   EDITION: trixie | rolling | security | resolute
#
# apksigner asks for the keystore password on this terminal; it is never an
# argument, an environment variable, a file or a log line. Keystores live
# outside every repository, in $THOTHTERM_SECURE_DIR (default ~/secure).
# tools/sign-all-apks.sh, which asks once for several editions, instead hands
# the password over on file descriptor 3 (a pipe) and sets
# THOTHTERM_KS_PASS_FD=3; nothing else is accepted.
#
# The unsigned APK is left untouched. The signed APK keeps its zip alignment
# (--alignment-preserved, v1 off), so it stays the reproducible F-Droid build
# plus a signature: zipalign re-aligning it would break F-Droid's match, so
# alignment is checked, not changed. The result must carry exactly the
# certificate F-Droid lists for the app, and every non-signature entry must
# match the unsigned input; otherwise the signed file is removed and the
# script exits nonzero. SHA-256 sums of both files go to SIGNED.apk.sha256.
set -euo pipefail
umask 077

die() { echo "sign-apk: $*" >&2; exit 1; }

[ $# -eq 3 ] || die "usage: $0 trixie|rolling|security|resolute UNSIGNED.apk SIGNED.apk"
edition=$1 in=$2 out=$3

# edition -> package | keystore (relative to the secure dir) | alias |
# certificate SHA-256 (AllowedAPKSigningKeys in fdroiddata)
case "$edition" in
    trixie)   map="com.thothterm.debian|trixie/thothterm-trixie-release.p12|thothterm-trixie|ca326f0676474f7de4813cd27ec8c618767926790be5e6936c4c112e2bab5ca6" ;;
    rolling)  map="com.thothterm.arch|rolling/thothterm-rolling-release.p12|thothterm-rolling|3f85da4f9ba64a3ac3cc449d6f09c224d767891fb2f104550b1274191f0bf679" ;;
    security) map="com.thothterm.security|security/thothterm-security-release.p12|thothterm-security|24dd0902a3f370f55c184445d36c3dda7dcfc556b89a7da0a261e4fc88cbe3c6" ;;
    resolute) map="com.thothterm.ubuntu|resolute/thothterm-resolute-release.p12|thothterm-resolute|56319db757f0936db0b956d154adc78b7d9598416524f080adc61575a2df014a" ;;
    *) die "unknown edition '$edition'" ;;
esac
IFS='|' read -r pkg ks_rel alias cert <<< "$map"
ks="${THOTHTERM_SECURE_DIR:-$HOME/secure}/$ks_rel"

[ -f "$ks" ] || die "no keystore at $ks"
[ -f "$in" ] || die "no unsigned APK at $in"
[ ! -e "$out" ] || die "$out exists; refusing to overwrite it"
[ "$(realpath -m "$in")" != "$(realpath -m "$out")" ] || die "input and output are the same file"

if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/jdk21/bin/java" ]; then export JAVA_HOME="$HOME/jdk21"; fi
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
bt=$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/* 2>/dev/null | sort -V | tail -1)
apksigner="$bt/apksigner" zipalign="$bt/zipalign"
[ -x "$apksigner" ] && [ -x "$zipalign" ] || die "no apksigner/zipalign in ${bt:-the Android SDK}"
command -v python3 >/dev/null || die "python3 is needed to compare the APKs"

# The input must be the unsigned build of this edition.
if "$apksigner" verify "$in" >/dev/null 2>&1; then die "$in is already signed"; fi
badging=$("$bt/aapt2" dump badging "$in" 2>/dev/null) || die "cannot read $in"
badging=${badging%%$'\n'*}
case "$badging" in *"name='$pkg'"*) ;; *) die "$in is not $pkg: $badging" ;; esac
"$zipalign" -c -p 4 "$in" >/dev/null || die "$in is not 4-byte aligned (with page-aligned .so)"

signed_ok=0
trap '[ "$signed_ok" = 1 ] || rm -f "$out" "$out.idsig"' EXIT
pass_args=()
if [ -n "${THOTHTERM_KS_PASS_FD:-}" ]; then
    [ "$THOTHTERM_KS_PASS_FD" = 3 ] && [ -p /dev/fd/3 ] || die "THOTHTERM_KS_PASS_FD must be 3, a pipe"
    pass_args=(--ks-pass file:/dev/fd/3)
    echo "Signing $in as $pkg with alias $alias."
else
    echo "Signing $in as $pkg with alias $alias; apksigner asks for the keystore password."
fi
"$apksigner" sign --alignment-preserved true --v1-signing-enabled false \
    --ks "$ks" --ks-key-alias "$alias" "${pass_args[@]}" --out "$out" "$in"
rm -f "$out.idsig"

"$zipalign" -c -p 4 "$out" >/dev/null || die "signed APK lost its alignment"
certs=$("$apksigner" verify -v --print-certs "$out") || die "signature does not verify"
got=$(printf '%s\n' "$certs" | awk -F': ' '/certificate SHA-256 digest/{print $NF; exit}')
[ "$got" = "$cert" ] || die "signed with certificate $got, expected $cert"
printf '%s\n' "$certs" | grep -q "v1 scheme (JAR signing): false" || die "v1 signature present"

python3 -I - "$in" "$out" <<'EOF' || die "signed APK differs from the unsigned one outside META-INF signatures"
import sys, zipfile
def entries(path):
    with zipfile.ZipFile(path) as z:
        return {i.filename: (i.CRC, i.file_size) for i in z.infolist()}
a, b = entries(sys.argv[1]), entries(sys.argv[2])
if a != b:
    print("differing entries:", sorted(set(a.items()) ^ set(b.items()))[:10], file=sys.stderr)
    sys.exit(1)
print(f"{len(a)} entries identical to the unsigned APK")
EOF
signed_ok=1

chmod 644 "$out"
(cd "$(dirname "$out")" && sha256sum "$(basename "$out")") > "$out.sha256"
(cd "$(dirname "$in")" && sha256sum "$(basename "$in")") >> "$out.sha256"
echo "Certificate SHA-256: $got (matches F-Droid's AllowedAPKSigningKeys for $pkg)"
cat "$out.sha256"
