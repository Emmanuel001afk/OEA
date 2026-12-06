set -euo pipefail
cd /home/user/OEA
set -euo pipefail
ASSETS=("$RUNNER_TEMP/OEA-laptop-x86_64.apk" "$RUNNER_TEMP/OEA-laptop-windows.zip")
if gh release view oea-laptop-latest >/dev/null 2>&1; then
  gh release upload oea-laptop-latest "${ASSETS[@]}" --clobber
else
  gh release create oea-laptop-latest "${ASSETS[@]}" \
    --title "OEA for laptop Android" \
    --notes "OEA, the Android launcher, as a release build (minified and resource-shrunk like the phone APK) with x86_64 native libraries. Install it in Waydroid, Android-x86 or an x86_64 emulator and set OEA as Home; its Home screen, drawer, arcade and games then run with the mouse and keyboard. On Windows, extract OEA-laptop-windows.zip and double-click OEA-Laptop-Setup.cmd. Guide: docs/oea-on-a-laptop.md."
fi
