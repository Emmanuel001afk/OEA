set -euo pipefail
cd /home/user/OEA
if [ -n "${OEA_DEBUG_KEYSTORE_BASE64:-}" ]; then
  mkdir -p "$HOME/.android"
  printf '%s' "$OEA_DEBUG_KEYSTORE_BASE64" | base64 -d > "$HOME/.android/debug.keystore"
  echo "::notice::Signing with the stable OEA key from OEA_DEBUG_KEYSTORE_BASE64."
else
  echo "::warning::OEA_DEBUG_KEYSTORE_BASE64 is not set: this APK is signed with a new random key and cannot update a previously installed OEA in place."
fi