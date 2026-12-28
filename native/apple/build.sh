#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/.."
sdk=${1:-macosx}
case "$sdk" in
    macosx) target=arm64-apple-macos14.0; platform=macosArm64 ;;
    iphoneos) target=arm64-apple-ios17.0; platform=iosArm64 ;;
    iphonesimulator) target=arm64-apple-ios17.0-simulator; platform=iosSimulatorArm64 ;;
    *) echo "Expected macosx, iphoneos or iphonesimulator" >&2; exit 2 ;;
esac
version=$(plutil -extract version raw ../frontend/package.json)
revision=1
configuration=debugStatic
app="build/$platform/CanabicultarrPrototype.app"
bundle_id=app.canabicultarr.prototype
sources=(apple/*.swift)
if [[ "$sdk:${2:-}" == macosx:--dmg ]]; then
    [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[0-9]+)?$ ]] || exit 2
    revision="${GITHUB_RUN_NUMBER:-1}.${GITHUB_RUN_ATTEMPT:-1}"
    [[ "$revision" =~ ^[1-9][0-9]*\.[1-9][0-9]*$ ]] || exit 2
    configuration=releaseStatic
    mkdir -p "build/$platform"
    archive=$(mktemp -d "$PWD/build/$platform/archive.XXXXXXXX")
    trap 'rm -rf "$archive"' EXIT
    app="$archive/volume/Canabicultarr Native.app"
elif [[ "$sdk" == iphonesimulator && ${2:-} == --smoke ]]; then
    app="build/$platform/SimulatorSmoke.app"
    bundle_id+=.smoke
    sources=(apple/Sites.swift apple/ReminderPlan.swift apple/Connection.swift apple/KeychainStore.swift apple/PairingImage.swift tests/AppleServerSync.swift tests/AppleReminderSmoke.swift tests/simulator/*.swift)
elif [[ -n ${2:-} ]]; then
    echo "Expected macosx --dmg or iphonesimulator --smoke" >&2
    exit 2
fi
library="engine/build/bin/$platform/$configuration/libcanabicultarr.a"
if [[ "$sdk" == macosx ]]; then
    resources="$app/Contents/Resources"
    binaries="$app/Contents/MacOS"
    plist="$app/Contents/Info.plist"
else
    resources="$app"
    binaries="$app"
    plist="$app/Info.plist"
fi

mkdir -p "$resources" "$binaries"
linker=(-Xlinker -dead_strip)
if [[ "$configuration" == releaseStatic ]]; then
    linker+=(-O -whole-module-optimization)
fi
if [[ "$sdk" == iphonesimulator ]]; then
    # Simulator Keychain reads the app identity from the binary, without a provisioning profile.
    entitlements="build/$platform/$bundle_id.entitlements"
    plutil -create xml1 "$entitlements"
    plutil -insert application-identifier -string "TESTSIM000.$bundle_id" "$entitlements"
    linker+=(-Xlinker -sectcreate -Xlinker __TEXT -Xlinker __entitlements -Xlinker "$entitlements")
fi
xcrun --sdk "$sdk" swiftc -sdk "$(xcrun --sdk "$sdk" --show-sdk-path)" \
    -target "$target" -swift-version 6 -parse-as-library -I include "${sources[@]}" \
    "$library" "${linker[@]}" -lsqlite3 -lc++ -o "$binaries/Prototype"
if [[ ${2:-} != --smoke ]]; then
    catalog="$PWD/build/$platform/WebIcons.xcassets"
    python3 -B icons/catalog.py "$catalog"
    devices=(--target-device iphone --target-device ipad --minimum-deployment-target 17.0)
    if [[ "$sdk" == macosx ]]; then
        devices=(--target-device mac --minimum-deployment-target 14.0)
    fi
    xcrun --sdk "$sdk" actool "$catalog" --compile "$(cd "$resources" && pwd)" --platform "$sdk" "${devices[@]}"
    cp icons/NOTICE.txt "$resources/WebIcons-LICENSE.txt"
fi
cp strings/{en,fr,stages}.json "$resources/"
cp ../frontend/public/icons/app-192{,-light}.png "$resources/"
plutil -create xml1 "$plist"
plutil -insert CFBundleIdentifier -string "$bundle_id" "$plist"
plutil -insert CFBundleName -string Canabicultarr "$plist"
plutil -insert CFBundleExecutable -string Prototype "$plist"
plutil -insert CFBundlePackageType -string APPL "$plist"
plutil -insert CFBundleVersion -string "$revision" "$plist"
plutil -insert CFBundleShortVersionString -string "${version%%-*}" "$plist"
plutil -insert CFBundleDevelopmentRegion -string en "$plist"
for language in en fr; do
    mkdir -p "$resources/$language.lproj"
    info="$resources/$language.lproj/InfoPlist.strings"
    plutil -create xml1 "$info"
    for pair in NSBluetoothAlwaysUsageDescription:bleReason NSCameraUsageDescription:cameraReason NSFaceIDUsageDescription:unlockReason NSLocalNetworkUsageDescription:networkReason; do
        value=$(plutil -extract "${pair#*:}" raw "strings/$language.json")
        plutil -insert "${pair%:*}" -string "$value" "$info"
        if [[ "$language" == en ]]; then
            plutil -insert "${pair%:*}" -string "$value" "$plist"
        fi
    done
done
if [[ "$sdk" == macosx ]]; then
    GO111MODULE=off CGO_ENABLED=0 GOARCH=arm64 go build -trimpath -ldflags="-s -w" \
        -o "$binaries/desktop-lan" ../infrastructure/desktop/lan
    if [[ "$configuration" == releaseStatic ]]; then
        icons="$archive/AppIcon.iconset"
        mkdir "$icons"
        for size in 16 32 128 256 512; do
            sips -z "$size" "$size" ../frontend/public/icons/app-512.png --out "$icons/icon_${size}x${size}.png" >/dev/null
            sips -z "$((2*size))" "$((2*size))" ../frontend/public/icons/app-512.png --out "$icons/icon_${size}x${size}@2x.png" >/dev/null
        done
        iconutil -c icns "$icons" -o "$resources/AppIcon.icns"
        plutil -insert CFBundleIconFile -string AppIcon.icns "$plist"
        plutil -insert LSMinimumSystemVersion -string 14.0 "$plist"
        plutil -replace CFBundleName -string "Canabicultarr Native" "$plist"
        chmod -R u=rwX,go=rX "$archive/volume"
        xcrun strip -S -x "$binaries/Prototype"
    fi
    codesign --force -s - "$binaries/desktop-lan"
    codesign --force -s - "$app"
    if [[ "$configuration" == releaseStatic ]]; then
        codesign --verify --deep --strict "$app"
        ln -s /Applications "$archive/volume/Applications"
        name="Canabicultarr-Native-$version-macos-arm64.dmg"
        hdiutil create -quiet -format UDZO -fs HFS+ -volname "Canabicultarr Native" \
            -srcfolder "$archive/volume" "$archive/$name"
        hdiutil verify -quiet "$archive/$name"
        mv "$archive/$name" "build/$platform/$name"
        echo "build/$platform/$name"
        exit 0
    fi
else
    plutil -insert MinimumOSVersion -string 17.0 "$plist"
    plutil -insert UIDeviceFamily -json '[1,2]' "$plist"
    plutil -insert UILaunchScreen -json '{}' "$plist"
    if [[ "$sdk" == iphonesimulator ]]; then
        codesign --force -s - "$app"
        codesign --verify --strict "$app"
    fi
fi
echo "$app"
