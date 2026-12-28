#!/usr/bin/env bash
set -euo pipefail
umask 022

cd "$(dirname "$0")/.."
case "${1:-}" in
    amd64) target=linuxX64; machine="Advanced Micro Devices X86-64" ;;
    arm64) target=linuxArm64; machine=AArch64 ;;
    *) echo "Usage: linux/package.sh amd64|arm64" >&2; exit 2 ;;
esac
arch=$1
version=$(python3 -c 'import json; print(json.load(open("../frontend/package.json"))["version"])')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[0-9]+)?$ ]] || exit 2
out="build/$target"
mkdir -p "$out"
stage=$(mktemp -d "$out/package.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT

name=canabicultarr-native
app="$stage/usr/lib/$name"
install -d -m 755 "$stage" "$stage/DEBIAN" "$app/linux" "$app/strings" \
    "$stage/usr/bin" "$stage/usr/share/applications" "$stage/usr/share/icons/hicolor/512x512/apps"
install -m 644 linux/*.py "$app/linux/"
printf '%s\n' "$version" > "$app/VERSION"
install -D -m 644 -t "$app/icons" icons/web.json icons/NOTICE.txt
install -m 644 strings/*.json "$app/strings/"
install -m 644 ../frontend/public/icons/app-512.png "$stage/usr/share/icons/hicolor/512x512/apps/$name.png"
install -m 644 "engine/build/bin/$target/releaseShared/libcanabicultarr.so" "$app/"
install -m 755 "$out/desktop-lan" "$app/"
for binary in "$app/libcanabicultarr.so" "$app/desktop-lan"; do
    LC_ALL=C readelf -h "$binary" | grep -F "$machine" >/dev/null
done

cat > "$stage/usr/bin/$name" <<'SH'
#!/bin/sh
exec /usr/bin/python3 -EsB /usr/lib/canabicultarr-native/linux/sites.py
SH
chmod 755 "$stage/usr/bin/$name"
cat > "$stage/usr/share/applications/$name.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Canabicultarr Native
Comment=Open your local plant journal or connect to a server
Comment[fr]=Ouvrir le journal local ou se connecter à un serveur
Exec=$name
Icon=$name
Terminal=false
Categories=Utility;
EOF
desktop-file-validate "$stage/usr/share/applications/$name.desktop"
cat > "$stage/DEBIAN/control" <<EOF
Package: $name
Version: ${version/-/~}
Architecture: $arch
Section: utils
Priority: optional
Maintainer: Canabicultarr contributors <noreply@github.com>
Recommends: fonts-noto-color-emoji
Depends: python3 (>= 3.10), python3-gi, python3-gi-cairo, gir1.2-gtk-4.0, librsvg2-common, gir1.2-secret-1, python3-pil, python3-zxing-cpp, python3-bleak, libcurl4t64 | libcurl4, ca-certificates
Description: Native plant journal with offline storage and optional site sharing
EOF
chmod 644 "$stage/DEBIAN/control" "$stage/usr/share/applications/$name.desktop"
package="$out/Canabicultarr-Native-$version-linux-$arch.deb"
dpkg-deb --build --root-owner-group "$stage" "$package"
test "$(dpkg-deb -f "$package" Architecture)" = "$arch"
test "$(dpkg-deb -f "$package" Version)" = "${version/-/~}"
