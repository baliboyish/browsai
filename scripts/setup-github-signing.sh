#!/usr/bin/env bash
set -euo pipefail

# Idempotently creates a single permanent BrowsAI release keystore locally
# (~/.config/browsai/browsai-release.jks) and uploads the same credentials to
# GitHub Actions secrets so local builds and GitHub Releases share one
# signing certificate (enabling in-place Obtainium upgrades).

REPO="${BROWSAI_REPO:-baliboyish/browsai}"
CONFIG_DIR="${HOME}/.config/browsai"
KEYSTORE="${CONFIG_DIR}/browsai-release.jks"
PROPS="${CONFIG_DIR}/keystore.properties"
ALIAS="${ANDROID_KEY_ALIAS:-browsai}"

mkdir -p "$CONFIG_DIR"
chmod 700 "$CONFIG_DIR"

if ! command -v keytool >/dev/null 2>&1; then
  echo "error: keytool not found (install JDK 17+)" >&2
  exit 1
fi
if ! command -v gh >/dev/null 2>&1; then
  echo "error: gh CLI not found (install GitHub CLI and run 'gh auth login')" >&2
  exit 1
fi

if [ -f "$PROPS" ] && [ -f "$KEYSTORE" ]; then
  echo "Reusing existing keystore at $KEYSTORE"
  STORE_PASS=$(grep -E '^storePassword=' "$PROPS" | cut -d= -f2-)
  KEY_PASS=$(grep -E '^keyPassword=' "$PROPS" | cut -d= -f2-)
  ALIAS=$(grep -E '^keyAlias=' "$PROPS" | cut -d= -f2-)
else
  if [ -f "$KEYSTORE" ]; then
    echo "error: $KEYSTORE exists without $PROPS; please restore $PROPS or move the keystore aside." >&2
    exit 1
  fi
  STORE_PASS=$(openssl rand -base64 24 | tr -d '\n=/+')
  KEY_PASS="$STORE_PASS"
  echo "Generating new permanent release keystore at $KEYSTORE (alias=$ALIAS)…"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storetype JKS \
    -alias "$ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$STORE_PASS" \
    -keypass "$KEY_PASS" \
    -dname "CN=BrowsAI, O=baliboyish, C=ID"
  umask 077
  cat > "$PROPS" <<EOF
storeFile=$KEYSTORE
storePassword=$STORE_PASS
keyAlias=$ALIAS
keyPassword=$KEY_PASS
EOF
  chmod 600 "$KEYSTORE" "$PROPS"
  echo "Saved local signing config to $PROPS (keep a private backup of $KEYSTORE!)."
fi

echo
echo "=== Signing Certificate Fingerprint ==="
keytool -list -v -keystore "$KEYSTORE" -storepass "$STORE_PASS" -alias "$ALIAS" | grep -E "SHA1:|SHA256:|Owner:"

echo
echo "Uploading signing secrets to GitHub repo $REPO…"
base64 < "$KEYSTORE" | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 -R "$REPO"
printf '%s' "$STORE_PASS" | gh secret set ANDROID_KEYSTORE_PASSWORD -R "$REPO"
printf '%s' "$ALIAS" | gh secret set ANDROID_KEY_ALIAS -R "$REPO"
printf '%s' "$KEY_PASS" | gh secret set ANDROID_KEY_PASSWORD -R "$REPO"

echo
echo "Done! Local Gradle builds and GitHub Release workflows for $REPO will now share this signing certificate."
