#!/bin/sh
set -eu

runtime=$1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$runtime/ini" "$runtime/notices"
# The local archive override stays pinned to the verified PHP 8.5.13 build.
expected_sha256=3df6d6dbe3b79d2d0ed045a7bc92e442f3a65083cf808620e101b86b7ffe5af6
archive=/run/secrets/windows_php_archive
if ! test -f "$archive"; then
    archive=$work/php.zip
    url=https://bin.nativephp.com/main/desktop/win/x64/php-8.5.zip
    checksum=$(curl -fsSL --retry 3 "$url.sha256")
    expected_sha256=$(printf '%s\n' "$checksum" | awk 'NR == 1 { print $1 }')
    if ! printf '%s\n' "$expected_sha256" | grep -Eq '^[0-9a-f]{64}$'; then
        echo 'NativePHP did not provide a valid SHA-256 checksum.' >&2
        exit 1
    fi
    curl -fsSL --retry 3 "$url" -o "$archive"
fi
if ! printf '%s  %s\n' "$expected_sha256" "$archive" | sha256sum -c; then
    echo 'Windows PHP archive does not match its expected checksum.' >&2
    exit 1
fi
unzip -q "$archive" php.exe -d "$runtime"
cp /etc/ssl/certs/ca-certificates.crt "$runtime/cert.pem"

# NativePHP/php-bin commit c4d0b4ad6df1f0fef196c22b2cac0d26b4658b38, license-files subtree.
# GitHub timestamps the ZIP at download time, so verify each notice by its content.
tree=87919b738d9be1e0eccda70b99208bd199e28b8b
curl -fsSL --retry 4 --connect-timeout 10 --max-time 60 --max-filesize 1048576 \
    "https://codeload.github.com/NativePHP/php-bin/zip/$tree" -o "$work/notices.zip"
while read -r digest notice; do
    unzip -p "$work/notices.zip" "php-bin-$tree/$notice" > "$runtime/notices/$notice"
    printf '%s  %s\n' "$digest" "$runtime/notices/$notice" | sha256sum -c
done <<'NOTICES'
b42e4df5e50e6ecda1047d503d6d91d71032d09ed1027ba1ef29eed26f890c5a  src_php-src_0.txt
509aeb3be64e428d7e0004ce224620ab01bf94adaacefbb449611939df56bc5b  zend.txt
d8d3ec04702c55302a070a040ed7a91980d1468777e7882390b23945baae5f7b  ext_zip_0.txt
3d180008e36922a4e8daec11c34c7af264fed5962d07924aea928c38e8663c94  lib_brotli_0.txt
f002b062f315b3784e8f7b6dd646f4f855063d88bf7b8938db291eed5d0b54f6  lib_bzip2_0.txt
82f2f4427d6545ee5aaac4f0b80428da6cc8ba41c2cf5da3a03680ec327b9681  lib_curl_0.txt
bd36c8b474855fa294c2ec5c184544478ef3720aad37d65a6296a4f264fd2d3b  lib_freetype_0.txt
451167c55c0fa447cc2d5632714f5e3c567fe4f1e1badefab2c1333852198aca  lib_icu_0.txt
8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903  lib_libiconv-win_0.txt
e10114e6e40f3d0311c401ca25245ac5ef459a43c20f976fd63f03e816f5741f  lib_libjpeg_0.txt
bdb0a645ea18c60507d0368379b1ac5474b92255fcc2d115e07486a7672ba526  lib_libpng_0.txt
508a76d186356c0dd807a670ef510964f8724557024796a2c426c6c0e19ab683  lib_libsodium_0.txt
5aec868f669e384a22372a4e8a1a6cd7d44c64cd451f960ca69cc170d1e13acf  lib_libwebp_0.txt
5d4873884a890122a4b9b20ad56ac6f7da1d796a5bfcf04a427970ac96217626  lib_libxml2_0.txt
01c022eca6d566e2e8792fd0f091a28653b2a608319922bcd4de91c49d1438e1  lib_libzip_0.txt
f7f9633cf9ff2f1333f3d7ce46973a8716a4d2a2815ad56f30d437d5fea7bafe  lib_libssh2_0.txt
6b94f3abc1aabd0c72a7c7d92a77f79dda7c8a0cb3df839a97890b4116a2de2a  lib_nghttp2_0.txt
70ba5469ea0bab6e18a32d7009068f996503168d27be57747e08da34337ff26f  lib_onig_0.txt
7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a  lib_openssl_0.txt
f0d04070012ecc2f0346cbde39904542f334f3e781982d7efe71e54f3162ba25  lib_sqlite_0.txt
616a3ad264ce29b8f1cb97e53037b139d406899ca8d1f799651e17bfa09830b8  lib_xz_0.txt
a9945e9c00a4a5ade7a5027a296b50d4cf14526c141a28b84a3c4377e334d335  lib_zlib_0.txt
NOTICES

cat > "$runtime/php.ini" <<'INI'
expose_php=Off
display_errors=Off
log_errors=On
openssl.cafile="${CANABICULTARR_CA_FILE}"
curl.cainfo="${CANABICULTARR_CA_FILE}"
INI
