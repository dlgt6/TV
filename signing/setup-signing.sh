#!/usr/bin/env bash
# Prepare local.properties (Android SDK + fixed release signing) for GitHub Actions.
# Shared by the leanback (TV) and mobile workflows so both flavors are signed
# with the same key and can overwrite-install over previous builds.
#
# Signing source priority:
#   1. signing/signing.properties (+ the storeFile it points to, or auto-detected)
#   2. Keystore files committed under signing/ (*.jks, *.keystore, *.p12, *.pfx, *.b64)
#      Default when no signing.properties: password fongmi-custom-fixed, alias custom
#   3. GitHub Secrets KEYSTORE_BASE64 / STORE_PASSWORD / KEY_PASSWORD /
#      KEY_ALIAS / STORE_TYPE (optional fallback)
#   4. Fresh throwaway key (WARNING: signature changes every run)
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"
shopt -s nullglob

: "${ANDROID_SDK_ROOT:=${ANDROID_HOME:-}}"
if [ -z "$ANDROID_SDK_ROOT" ]; then
    echo "ERROR: ANDROID_SDK_ROOT / ANDROID_HOME is not set" >&2
    exit 1
fi

DEFAULT_PASSWORD="fongmi-custom-fixed"
DEFAULT_ALIAS="custom"
PROPS="signing/signing.properties"
KEYSTORE_OUT="custom-release.keystore"

rm -f "$KEYSTORE_OUT" "keytool-check.err"

read_prop() {
    [ -f "$PROPS" ] || return 0
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$PROPS" | head -n 1 | tr -d '\r'
}

detect_store_type() {
    local magic
    magic="$(od -An -tx1 -N4 "$KEYSTORE_OUT" | tr -d ' \n')"
    case "$magic" in
        feedfeed) echo "JKS" ;;
        *) echo "PKCS12" ;;
    esac
}

SRC=""
SIGN_PASS=""
SIGN_KEY_PASS=""
SIGN_ALIAS=""
SIGN_TYPE=""
SOURCE_DESC=""

# 1) Explicit configuration in signing/signing.properties
if [ -f "$PROPS" ]; then
    CFG_FILE="$(read_prop storeFile)"
    if [ -n "$CFG_FILE" ]; then
        if [ -f "$CFG_FILE" ]; then
            SRC="$CFG_FILE"
        elif [ -f "signing/$CFG_FILE" ]; then
            SRC="signing/$CFG_FILE"
        else
            echo "ERROR: storeFile not found: $CFG_FILE (relative to repo root or signing/)" >&2
            exit 1
        fi
    else
        for cand in signing/*.jks signing/*.keystore signing/*.p12 signing/*.pfx signing/*.b64; do
            [ -f "$cand" ] && SRC="$cand" && break
        done
    fi
    if [ -z "$SRC" ]; then
        echo "ERROR: signing/signing.properties exists but no keystore file was found in signing/" >&2
        exit 1
    fi
    SIGN_PASS="$(read_prop storePassword)"
    [ -z "$SIGN_PASS" ] && SIGN_PASS="$(read_prop password)"
    SIGN_PASS="${SIGN_PASS:-$DEFAULT_PASSWORD}"
    SIGN_KEY_PASS="$(read_prop keyPassword)"
    SIGN_KEY_PASS="${SIGN_KEY_PASS:-$SIGN_PASS}"
    SIGN_ALIAS="$(read_prop keyAlias)"
    SIGN_ALIAS="${SIGN_ALIAS:-$DEFAULT_ALIAS}"
    SIGN_TYPE="$(read_prop storeType)"
    SOURCE_DESC="$PROPS -> $SRC"
fi

# 2) Keystore committed directly in signing/
if [ -z "$SRC" ]; then
    for cand in signing/*.jks signing/*.keystore signing/*.p12 signing/*.pfx signing/*.b64; do
        [ -f "$cand" ] && SRC="$cand" && break
    done
    if [ -n "$SRC" ]; then
        SIGN_PASS="$DEFAULT_PASSWORD"
        SIGN_KEY_PASS="$SIGN_PASS"
        SIGN_ALIAS="$DEFAULT_ALIAS"
        SOURCE_DESC="$SRC (default password/alias; see signing/signing.properties.example to override)"
    fi
fi

if [ -n "$SRC" ]; then
    case "$SRC" in
        *.b64) base64 -d "$SRC" > "$KEYSTORE_OUT" ;;
        *) cp "$SRC" "$KEYSTORE_OUT" ;;
    esac
    [ -s "$KEYSTORE_OUT" ] || { echo "ERROR: failed to decode/copy keystore from $SRC" >&2; exit 1; }
    SIGN_TYPE="${SIGN_TYPE:-$(detect_store_type)}"
elif [ -n "${KEYSTORE_BASE64:-}" ]; then
    printf '%s' "$KEYSTORE_BASE64" | base64 -d > "$KEYSTORE_OUT"
    [ -s "$KEYSTORE_OUT" ] || { echo "ERROR: failed to decode KEYSTORE_BASE64 secret" >&2; exit 1; }
    SIGN_PASS="${STORE_PASSWORD:-$(openssl rand -hex 16)}"
    SIGN_KEY_PASS="${KEY_PASSWORD:-$SIGN_PASS}"
    SIGN_ALIAS="${KEY_ALIAS:-$DEFAULT_ALIAS}"
    SIGN_TYPE="${STORE_TYPE:-$(detect_store_type)}"
    SOURCE_DESC="GitHub Secrets KEYSTORE_BASE64"
else
    echo "WARNING: no keystore in signing/ and no KEYSTORE_BASE64 secret; generating a throwaway key." >&2
    echo "WARNING: APK signature will change on every run (uninstall the old APK before installing)." >&2
    SIGN_PASS="$(openssl rand -hex 16)"
    SIGN_KEY_PASS="$SIGN_PASS"
    SIGN_ALIAS="$DEFAULT_ALIAS"
    SIGN_TYPE="PKCS12"
    keytool -genkeypair -v \
        -keystore "$KEYSTORE_OUT" -storetype "$SIGN_TYPE" \
        -alias "$SIGN_ALIAS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$SIGN_PASS" -keypass "$SIGN_KEY_PASS" \
        -dname "CN=FongMi Custom, OU=Custom, O=Custom, L=Taipei, ST=Taipei, C=TW" >/dev/null
    SOURCE_DESC="throwaway generated key"
fi

# Verify store type, password, alias and key password before Gradle starts.
if ! keytool -list -keystore "$KEYSTORE_OUT" -storetype "$SIGN_TYPE" \
        -storepass "$SIGN_PASS" -alias "$SIGN_ALIAS" >/dev/null 2>keytool-check.err; then
    echo "ERROR: cannot unlock keystore (storeType=$SIGN_TYPE, alias=$SIGN_ALIAS)" >&2
    echo "Check storePassword/keyPassword/keyAlias/storeType in signing/signing.properties." >&2
    cat keytool-check.err >&2 || true
    keytool -list -keystore "$KEYSTORE_OUT" -storetype "$SIGN_TYPE" -storepass "$SIGN_PASS" 2>&1 | head -20 >&2 || true
    exit 1
fi
if ! keytool -exportcert -keystore "$KEYSTORE_OUT" -storetype "$SIGN_TYPE" \
        -storepass "$SIGN_PASS" -keypass "$SIGN_KEY_PASS" -alias "$SIGN_ALIAS" -rfc >/dev/null 2>keytool-check.err; then
    echo "ERROR: key password (keyPassword) does not match alias $SIGN_ALIAS" >&2
    cat keytool-check.err >&2 || true
    exit 1
fi
rm -f keytool-check.err

# Escape all non-alphanumeric characters as \uXXXX so Java Properties never
# misreads passwords containing spaces, '=', ':', '#', '$' or non-ASCII text.
python3 - "$ANDROID_SDK_ROOT" "$SIGN_TYPE" "$SIGN_ALIAS" "$SIGN_PASS" "$SIGN_KEY_PASS" > local.properties <<'PY'
import sys

def esc(value):
    return "".join(
        ch if ch.isascii() and (ch.isalnum() or ch in "-_./:") else "\\u%04x" % ord(ch)
        for ch in value
    )

sdk, store_type, alias, store_pass, key_pass = sys.argv[1:6]
entries = [
    ("sdk.dir", sdk),
    ("storeFile", "../custom-release.keystore"),
    ("storeType", store_type),
    ("keyAlias", alias),
    ("storePassword", store_pass),
    ("keyPassword", key_pass),
]
for key, value in entries:
    print(f"{key}={esc(value)}")
PY

echo "Signing ready: $SOURCE_DESC"
echo "  storeType=$SIGN_TYPE, keyAlias=$SIGN_ALIAS (password hidden)"
ls -lh "$KEYSTORE_OUT" local.properties
