#!/bin/sh
# Install the actual package in a clean Debian desktop environment.
set -eu
test "$#" -eq 1 || { echo "Usage: $0 PATH_TO_DEB" >&2; exit 2; }
package=$(realpath "$1")
case "$package" in
    *-amd64.deb) arch=amd64 ;;
    *-arm64.deb) arch=arm64 ;;
    *) echo "Expected the AMD64 or ARM64 native package." >&2; exit 2 ;;
esac
smoke=$(realpath "$(dirname "$0")/gtk_smoke.py")

docker run --init --rm -i --platform "linux/$arch" \
    --mount "type=bind,src=$package,dst=/tmp/native.deb,readonly" \
    --mount "type=bind,src=$smoke,dst=/tmp/gtk_smoke.py,readonly" \
    debian:13-slim sh -se <<'DEBIAN'
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y --no-install-recommends /tmp/native.deb >/dev/null
test -x /usr/bin/canabicultarr-native
/usr/bin/python3 -EsB -c "import bleak, gi, PIL, zxingcpp"

# Only add the test desktop after dependency resolution succeeds.
apt-get install -y --no-install-recommends dbus-daemon gnome-keyring xauth xvfb fonts-dejavu-core >/dev/null
useradd -m tester
install -d -o tester -g tester -m 700 /home/tester/runtime
install -m 644 /tmp/gtk_smoke.py /tmp/check-gtk.py
cd /usr/lib/canabicultarr-native/linux

# Use a private session bus and a disposable keyring. The fixture site ID is the test credential.
cat >/tmp/check-profile.py <<'PY'
import sys
from pathlib import Path

sys.path.insert(0, str(Path.cwd()))
from account import Keyring
from sites import GLib, Gtk, activate

app = Gtk.Application(application_id="app.canabicultarr.test")
app.register()
activate(app)
window = app.get_active_window()
assert window.engine.directory == Path("/home/tester/local data/canabicultarr-prototype")
vault = Keyring()
creating = sys.argv[1] == "create"
if creating:
    assert window.views.get_visible_child_name() == "choose" and vault.load() is None
    window.local_choice.emit("clicked")
    while window.pending:
        GLib.MainContext.default().iteration(True)
    window.name.set_text("Étage")
    window.action.emit("clicked")
while window.pending:
    GLib.MainContext.default().iteration(True)
assert window.views.get_visible_child_name() == "local"
site, = window.sites
assert site.record["name"] == "Étage"
if creating:
    vault.save(site.record["id"])
else:
    assert vault.load() == site.record["id"]
    vault.remove()
    assert vault.load() is None
window.close()
PY

check_profile() {
    setpriv --reuid tester --regid tester --init-groups --no-new-privs --reset-env \
        env LANG=C.UTF-8 GTK_A11Y=none GSK_RENDERER=cairo XDG_DATA_HOME="/home/tester/local data" XDG_RUNTIME_DIR=/home/tester/runtime \
        timeout 90 dbus-run-session -- sh -ec '
            if [ "$1" = create ]; then
                umask 077
                head -c 36 /dev/urandom | base64 >"$HOME/unlock"
            fi
            gnome-keyring-daemon --unlock --components=secrets <"$HOME/unlock" >/dev/null
            exec xvfb-run -a /usr/bin/python3 -EsB /tmp/check-profile.py "$1"
        ' sh "$1"
}
check_profile create
apt-get install -y --reinstall --no-install-recommends /tmp/native.deb >/dev/null
check_profile reopen
echo "Installed profile and Secret Service session survived reinstallation."
exec setpriv --reuid tester --regid tester --init-groups --no-new-privs --reset-env \
    env LANG=C.UTF-8 GTK_A11Y=none GSK_RENDERER=cairo dbus-run-session -- xvfb-run -a \
    /usr/bin/python3 -EsB /tmp/check-gtk.py /usr/lib/canabicultarr-native/libcanabicultarr.so
DEBIAN
