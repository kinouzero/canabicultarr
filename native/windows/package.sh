#!/usr/bin/env bash
# Package the self-contained Windows output on the same NSIS toolchain as Desktop.
set -euo pipefail

if [[ $# != 1 || ! -d "$1" ]]; then
    echo "Usage: windows/package.sh WINUI_DIRECTORY" >&2
    exit 2
fi
app=$(cd "$1" && pwd)
cd "$(dirname "$0")/.."
for file in Canabicultarr.Desktop.exe Canabicultarr.Desktop.dll Canabicultarr.Desktop.pri canabicultarr.dll \
    coreclr.dll Microsoft.ui.xaml.dll desktop-lan.exe branding/app-192{,-light}.png strings/{en,fr,stages}.json; do
    [[ -s "$app/$file" ]] || { echo "Missing WinUI file: $file" >&2; exit 1; }
done
version=$(python3 -c 'import json; print(json.load(open("../frontend/package.json"))["version"])')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[0-9]+)?$ ]] || exit 2

mkdir -p build/windows
stage=$(mktemp -d build/windows/package.XXXXXXXX)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/payload"
cp -R "$app" "$stage/payload/app"
cp ../frontend/public/favicon.ico "$stage/payload/Canabicultarr.ico"
cp ../infrastructure/desktop/windows/installer.nsi "$stage/"
(cd "$stage" && makensis -V2 -DNATIVE "-DDESKTOP_VERSION=$version" installer.nsi)
mv "$stage/Canabicultarr-Native-$version-windows-x64.exe" build/windows/
