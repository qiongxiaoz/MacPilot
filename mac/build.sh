#!/bin/zsh
# Apple Silicon build. Optional: APP_SIGN_ID, PKG_SIGN_ID, NOTARY_PROFILE, MACPILOT_UPGRADE_FROM.
set -euo pipefail
signer="${APP_SIGN_ID:--}"
if [[ -n "${MACPILOT_UPGRADE_FROM:-}" ]]; then
  if [[ "$signer" == "-" ]]; then
    echo "Set APP_SIGN_ID to the existing signing identity for an upgrade." >&2
    exit 1
  fi
  # Resolve relative paths before switching to the repository root.
  previous="${MACPILOT_UPGRADE_FROM:a}"
fi
cd "${0:A:h}/.."
if [[ "$(uname -m)" != arm64 ]]; then
  echo "This package targets Apple Silicon." >&2
  exit 1
fi
mkdir -p .build
work="$(mktemp -d "$PWD/.build/macos.XXXXXXXX")"
echo "Build folder $work"
app="$work/host-root/MacPilot.app"
mic="$work/mic-root/SkydiveMobileMic.driver"
version="0.7.6"
product="$work/MacPilot-$version-arm64.pkg"
mkdir -p "$app/Contents/"{MacOS,Resources,Helpers} "$mic/Contents/MacOS" "$work/packages" "$work/SkydiveMobile.iconset"
export MACOSX_DEPLOYMENT_TARGET=14.0
uv sync --frozen --group mac --python 3.13 --quiet
python="$PWD/.venv/bin/python"
"$python" -m unittest discover -s tests -q
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/VoiceControl.swift mac/Tests/VoiceControlTest.swift -o "$work/check-voice"
"$work/check-voice"
xcrun swiftc -parse-as-library -warnings-as-errors -D CODEX_AUDIO_TESTS mac/CodexAudio.swift mac/Tests/CodexAudioTest.swift -o "$work/check-codex-audio"
"$work/check-codex-audio"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/CodexProjects.swift mac/Tests/CodexProjectsTest.swift -o "$work/check-projects"
"$work/check-projects"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/SpaceShortcut.swift mac/Tests/SpaceShortcutTest.swift -o "$work/check-spaces"
"$work/check-spaces"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/DesktopPointer.swift mac/Tests/DesktopPointerTest.swift -o "$work/check-pointer"
"$work/check-pointer"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/DesktopText.swift mac/Tests/DesktopTextTest.swift -o "$work/check-text"
"$work/check-text"
xcrun swiftc -parse-as-library -warnings-as-errors -D CARET_TESTS mac/Capture.swift mac/CaretProbe.swift mac/Tests/CaretProbeTest.swift -o "$work/check-caret"
"$work/check-caret"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/PermissionReturn.swift mac/Tests/PermissionReturnTest.swift -o "$work/check-permission"
"$work/check-permission"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/MacPilot.swift mac/Tests/MacPilotTest.swift -o "$work/check-pilot"
"$work/check-pilot"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/PilotTools.swift mac/Tests/PilotToolsTest.swift -o "$work/check-tools"
"$work/check-tools"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/LANInterface.swift mac/Tests/LANInterfaceTest.swift -o "$work/check-lan"
"$work/check-lan"
xcrun swiftc -parse-as-library -warnings-as-errors mac/App/DirectSettings.swift mac/Tests/DirectSettingsTest.swift -o "$work/check-direct"
"$work/check-direct"
sign_options=(--force --sign "$signer" --timestamp=none)
freeze_options=()
if [[ "$signer" != "-" ]]; then
  freeze_options+=(--codesign-identity "$signer")
fi
if [[ -n "${PKG_SIGN_ID:-}" ]]; then
  if [[ "$signer" == "-" ]]; then echo "APP_SIGN_ID required for distribution" >&2; exit 1; fi
  sign_options=(--force --sign "$signer" --options runtime --timestamp)
fi

if [[ "${HOST_ONLY:-0}" != 1 ]]; then
  cp mac/Driver/Info.plist "$mic/Contents/"
  xcrun clang -std=c11 -Wall -Werror -fvisibility=hidden -O2 -bundle \
      -framework CoreFoundation -framework CoreAudio mac/Driver/Mic.c -o "$mic/Contents/MacOS/SkydiveMic"
  codesign "${sign_options[@]}" "$mic"
  xcrun clang -std=c11 -Wall -Werror -framework CoreFoundation -framework CoreAudio \
      mac/Tests/DriverTest.c -o "$work/check-mic"
  "$work/check-mic" "$mic"
fi

cp mac/App/Info.plist "$app/Contents/"
mkdir -p "$app/Contents/Resources/guide"
cp shared/guide/English.json shared/guide/Issues.json shared/guide/steps*.json "$app/Contents/Resources/guide/"
mkdir -p "$app/Contents/Resources/guide/en"
cp shared/guide/*.png "$app/Contents/Resources/guide/"
cp shared/guide/en/*.png "$app/Contents/Resources/guide/en/"
cp -R mac/App/*.lproj "$app/Contents/Resources/"
xcrun swift mac/Icon.swift "$work/SkydiveMobile.iconset"
iconutil -c icns "$work/SkydiveMobile.iconset" -o "$app/Contents/Resources/SkydiveMobile.icns"
xcrun swiftc -O -parse-as-library -warnings-as-errors mac/Capture.swift mac/CaretProbe.swift -o "$app/Contents/Helpers/capture"
codesign "${sign_options[@]}" "$app/Contents/Helpers/capture"
xcrun swiftc -O -parse-as-library -warnings-as-errors mac/CodexAudio.swift -o "$app/Contents/Helpers/codex-audio"
codesign "${sign_options[@]}" "$app/Contents/Helpers/codex-audio"
xcrun swiftc -O -parse-as-library -warnings-as-errors mac/ConfirmUpgrade.swift -o "$app/Contents/Helpers/confirm-upgrade"
codesign "${sign_options[@]}" "$app/Contents/Helpers/confirm-upgrade"
xcrun swiftc -O -parse-as-library -warnings-as-errors mac/App/*.swift shared/Language.swift -o "$app/Contents/MacOS/SkydiveMobile"

# Collect only runtime dependencies, never project data or stored pairing keys.
"$python" -m PyInstaller --name RelayHost --windowed --onedir \
    --paths "$PWD/p2p-lab" \
    --distpath "$work/frozen" --workpath "$work/work" --specpath "$work" \
    --osx-bundle-identifier io.github.qiongxiaoz.MacPilot.Transport \
    --exclude-module tkinter --exclude-module numpy "${freeze_options[@]}" desktop.py > "$work/freeze.log" 2>&1 || {
      tail -25 "$work/freeze.log" >&2; exit 1
    }
ditto "$work/frozen/RelayHost.app" "$app/Contents/Helpers/RelayHost.app"
"$python" mac/Notices.py "$app/Contents/Resources/ThirdPartyNotices.txt"
codesign "${sign_options[@]}" "$app"
codesign --verify --deep --strict --verbose=2 "$app"
if [[ -n "${MACPILOT_UPGRADE_FROM:-}" ]]; then
  ./mac/check-upgrade.sh "$previous" "$app"
fi
if [[ "${HOST_ONLY:-0}" != 1 ]]; then codesign --verify --strict "$mic"; fi
"$app/Contents/Helpers/RelayHost.app/Contents/MacOS/RelayHost" --self-check
"$app/Contents/MacOS/SkydiveMobile" --self-check
"$app/Contents/MacOS/SkydiveMobile" --preview "$work/Mac.png"
"$python" mac/Tests/Smoke.py "$app"

if [[ "${HOST_ONLY:-0}" == 1 ]]; then
  archive="$work/MacPilot-$version-arm64.zip"
  ditto -c -k --keepParent "$app" "$archive"
  shasum -a 256 "$archive"
  exit 0
fi

package_component() {
  local component="$1" destination="$2" ident="$3"
  pkgbuild --analyze --root "$work/$component-root" "$work/$component.plist"
  "$python" -c '
import plistlib,sys,pathlib
path=pathlib.Path(sys.argv[1])
data=plistlib.loads(path.read_bytes())
for entry in data:
    entry["BundleIsRelocatable"]=False
    entry["BundleOverwriteAction"]="upgrade"
path.write_bytes(plistlib.dumps(data))' "$work/$component.plist"
  pkgbuild --root "$work/$component-root" --identifier "$ident" \
    --version "${4:-$version}" --install-location "$destination" --component-plist "$work/$component.plist" \
    --ownership recommended "$work/packages/$component.pkg"
}
package_component host /Applications io.github.qiongxiaoz.MacPilot.Host
package_component mic /Library/Audio/Plug-Ins/HAL io.github.kisara115522.SkydiveMobile.MicDriver 0.4.5
pkg_options=()
if [[ -n "${PKG_SIGN_ID:-}" ]]; then pkg_options+=(--sign "$PKG_SIGN_ID" --timestamp); fi
if grep -Eq 'RequireRestart|RequireShutdown' mac/distribution.xml; then
  echo "Unexpected restart requirement"; exit 1
fi
productbuild --distribution mac/distribution.xml --resources mac/Installer \
    --package-path "$work/packages" "${pkg_options[@]}" "$product"
if [[ -n "${NOTARY_PROFILE:-}" && -n "${PKG_SIGN_ID:-}" ]]; then
  xcrun notarytool submit "$product" --keychain-profile "$NOTARY_PROFILE" --wait
  xcrun stapler staple "$product"
  xcrun stapler validate "$product"
fi
/usr/sbin/installer -showChoicesXML -pkg "$product" -target / > "$work/choices.plist"
echo "Package $product"
shasum -a 256 "$product"
