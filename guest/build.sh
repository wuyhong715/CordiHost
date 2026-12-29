#!/bin/bash
# Run only inside the disposable ARM64 build container used by CI.
set -euo pipefail
[[ $(uname -m) = aarch64 && -f /.dockerenv ]]
export DEBIAN_FRONTEND=noninteractive LC_ALL=C
root=$(mktemp -d)
out=/out/guest
mkdir -p "$out"
apt-get -o Acquire::Retries=3 update
apt-get -o Acquire::Retries=3 install -y --no-install-recommends \
    mmdebstrap e2fsprogs ca-certificates python3 file initramfs-tools-core gzip lz4 curl gcc libc6-dev \
    libxcb1-dev libxcb-shm0-dev libturbojpeg0-dev
packages=(
    linux-image-arm64 initramfs-tools lz4 busybox-static kmod e2fsprogs util-linux
    bash ca-certificates sudo tini procps iproute2 less nano curl git openssh-client rsync tmux
    python3-venv unzip build-essential pkg-config
    # Keep the Xvfb compatibility desktop, and add the Mesa/DRM userspace
    # needed for the opt-in virtio-gpu Xorg profile.  The profile is selected
    # only after the guest sees a matching DRM card and render node.
    libgl1 libgl1-mesa-dri libegl1 libgbm1 libglx-mesa0 mesa-utils
    mesa-vulkan-drivers vulkan-tools xserver-xorg-core xserver-xorg-video-modesetting xserver-xorg-legacy
    libx11-xcb1 libxcb-dri3-0 libxcb-present0 libxcb-glx0 libxshmfence1
    libxcb-shm0 libturbojpeg0 python3 python3-pil python3-xlib python3-gi gir1.2-gtk-3.0
    xvfb x11-xserver-utils x11-utils xterm icewm xclip xdotool wmctrl
    fontconfig xfonts-base fonts-dejavu-core fonts-wqy-microhei x11-apps locales
    dbus-x11 xfconf libgarcon-common xdg-user-dirs xdg-utils desktop-file-utils
    shared-mime-info adwaita-icon-theme adwaita-icon-theme-legacy librsvg2-common
    thunar thunar-archive-plugin gvfs mousepad ristretto tumbler galculator
    xfce4-appfinder xfce4-taskmanager xarchiver zip bzip2 xz-utils 7zip
)
mmdebstrap --mode=root --variant=minbase --aptopt='Acquire::Retries "3"' \
    --aptopt='APT::Install-Recommends "false"' \
    --dpkgopt='path-exclude=/usr/share/man/*' \
    --dpkgopt='path-exclude=/usr/share/doc/*' \
    --dpkgopt='path-include=/usr/share/doc/*/copyright' \
    --include="$(IFS=,; echo "${packages[*]}")" trixie "$root" \
    https://deb.debian.org/debian

# Keep only the actual kernel in the bundle. The Debian initramfs locates
# the root disk by label even if AVF adds a block device before our disk.
kver=$(basename "$root"/lib/modules/*)
mkdir -p "$root/usr/local/lib"
cc -std=c17 -O2 -Wall -Wextra -Werror -fPIE -pie -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,relro,-z,now -s /src/cli/cordi.c -o "$root/usr/local/bin/cordi"
# Local image capture runs entirely as the unprivileged desktop user.
cc -std=c17 -O2 -Wall -Wextra -Werror -fPIC -shared -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,relro,-z,now,-z,defs -s /src/capture.c -o "$root/usr/local/lib/cordi_capture.so" \
    -lxcb -lxcb-shm -lturbojpeg
cp /src/files/agent.py "$root/usr/local/lib/cordi_agent.py"
cp /src/files/cordi-network.yml "$root/etc/"
cp /src/files/cordi-net "$root/usr/local/sbin/"
curl --fail --location --retry 4 --proto '=https' --proto-redir '=https' \
    https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel-linux-arm64 \
    -o /tmp/hev
echo '06d08f6f9f14a7531b929a80db46e7157c7fbf71ea633bee7c6e2592b0af69ca  /tmp/hev' | sha256sum -c -
install -m 755 /tmp/hev "$root/usr/local/sbin/hev-socks5-tunnel"
install -D -m 644 /src/hev-socks5-tunnel.LICENSE "$root/usr/share/doc/hev-socks5-tunnel/copyright"
cp /src/files/network.py "$root/usr/local/lib/cordi_network.py"
cp /src/files/exchange.py "$root/usr/local/lib/cordi_exchange.py"
cp /src/files/terminals.py "$root/usr/local/lib/cordi_terminals.py"
cp /src/files/desktop.py "$root/usr/local/lib/cordi_desktop.py"
cp /src/files/wire.py "$root/usr/local/lib/cordi_wire.py"
cp /src/files/graphics.py "$root/usr/local/lib/cordi_graphics.py"
# Prepare the bridge modules with the image's Python. First login can use
# the normal source-validated caches without compiling on the emulated CPU.
chroot "$root" python3 -I -m compileall -q --invalidation-mode timestamp /usr/local/lib
install -m 755 /src/files/cordi-app "$root/usr/local/bin/cordi-app"
install -m 755 /src/files/software.py "$root/usr/local/bin/cordi-software"
install -D -m 644 /src/files/cordi-software.desktop "$root/usr/local/share/applications/cordi-software.desktop"
cp -r /src/files/skel/. "$root/etc/skel/"
mkdir -p -m 700 "$root/etc/skel"/{Desktop,Documents,Downloads,Pictures,Projects,Share}
printf 'zh_CN.UTF-8 UTF-8\n' > "$root/etc/locale.gen"
chroot "$root" locale-gen
chroot "$root" /bin/sh -ec '
    for command in Xorg eglinfo glxinfo vulkaninfo xterm xrandr xrdb xclip xprop xdotool wmctrl setsid dbus-daemon dbus-uuidgen \
        thunar mousepad ristretto galculator xfce4-appfinder xfce4-taskmanager xarchiver; do
        command -v "$command" >/dev/null
    done
    test -f /usr/lib/xorg/modules/drivers/modesetting_drv.so
    test -f /etc/xdg/menus/xfce-applications.menu
    # Thunar and Ristretto request thumbnails over the session bus.
    service=/usr/share/dbus-1/services/org.xfce.Tumbler.Thumbnailer1.service
    grep -Fxq "Name=org.freedesktop.thumbnails.Thumbnailer1" "$service"
    test -x "$(sed -n "s/^Exec=//p" "$service")"
    desktop-file-validate /usr/local/share/applications/cordi-software.desktop
    update-desktop-database /usr/local/share/applications
'
chroot "$root" python3 -I -c 'import gi, locale; gi.require_version("Gtk", "3.0"); locale.setlocale(locale.LC_ALL, "zh_CN.UTF-8")'
echo 'Acquire::https::Proxy "http://127.0.0.1:3128";' > "$root/etc/apt/apt.conf.d/90cordihost"
mkdir -p "$root/etc/X11/xorg.conf.d"
cat > "$root/etc/X11/Xwrapper.config" <<'EOF_XWRAP'
allowed_users=anybody
needs_root_rights=yes
EOF_XWRAP
cat > "$root/etc/X11/xorg.conf.d/20-cordi-modesetting.conf" <<'EOF_XORG'
Section "Device"
    Identifier "CordiVirtioGPU"
    Driver "modesetting"
    Option "AccelMethod" "glamor"
EndSection

Section "Screen"
    Identifier "CordiScreen"
    Device "CordiVirtioGPU"
    DefaultDepth 24
    SubSection "Display"
        Depth 24
        Modes "1920x1200" "1920x1080" "1600x900" "1280x800" "1024x640" "800x600" "720x1024" "720x1200"
    EndSubSection
EndSection
EOF_XORG
cp /src/files/cordi-init "$root/usr/local/sbin/"
cp /src/files/bridge.py "$root/usr/local/sbin/cordi-bridge"
chmod 755 "$root"/usr/local/sbin/cordi-*
cp /src/files/bashrc "$root/etc/skel/.bashrc"
cp -r /src/files/icewm "$root/etc/skel/.icewm"
cp /src/theme.py "$root/tmp/cordi-theme.py"
chroot "$root" python3 -I /tmp/cordi-theme.py /etc/skel/.icewm/themes/Cordi /usr/local/lib
cp "$root/etc/skel/.icewm/themes/Cordi/wall.png" "$root/etc/skel/Pictures/青岚.png"
rm "$root/tmp/cordi-theme.py"
# virtio-gpu exposes DRM render/card nodes through the standard render/video
# groups. Keep the unprivileged desktop user able to use those nodes when the
# host QEMU supplies a virtio-gpu device, without granting extra capabilities.
for group in video render; do
    if ! chroot "$root" getent group "$group" >/dev/null; then
        chroot "$root" groupadd --system "$group"
    fi
done
chroot "$root" useradd -m -s /bin/bash -G video,render cordi
echo 'cordi ALL=(ALL) NOPASSWD: ALL' > "$root/etc/sudoers.d/cordi"
chmod 440 "$root/etc/sudoers.d/cordi"
echo 'cordihost' > "$root/etc/hostname"
printf '127.0.0.1 localhost\n127.0.1.1 cordihost\n::1 localhost\n' > "$root/etc/hosts"
: > "$root/etc/machine-id"
mkdir -p "$root/var/lib/dbus"
ln -sfn /etc/machine-id "$root/var/lib/dbus/machine-id"
: > "$root/etc/resolv.conf"
echo 'LABEL=cordiroot / ext4 defaults,noatime 0 1' > "$root/etc/fstab"
cat > "$root/etc/apt/sources.list" <<'EOF2'
deb https://deb.debian.org/debian trixie main
deb https://deb.debian.org/debian trixie-updates main
deb https://deb.debian.org/debian-security trixie-security main
EOF2
rm -rf "$root/var/lib/apt/lists/"* "$root/var/cache/apt/archives/"*.deb "$root"/var/log/*

# The APK already compresses this file. Use the kernel's fast LZ4 decoder
# at each boot. mkinitramfs falls back to gzip on kernels without RD_LZ4.
printf 'MODULES=list\nCOMPRESS=lz4\nBUSYBOX=y\n' > "$root/etc/initramfs-tools/conf.d/cordi"
printf 'virtio_pci\nvirtio_mmio\nvirtio_blk\nvirtio_console\nvirtio_gpu\ndrm\ndrm_kms_helper\npci_host_generic\next4\n' >> "$root/etc/initramfs-tools/modules"
echo 'RESUME=none' > "$root/etc/initramfs-tools/conf.d/resume"
# Only virtual hardware is present before switch_root. Omit the extra copy
# of the physical device description database, retaining the rootfs copy,
# udev itself, all drivers, persistent storage rules and label resolution.
cat > "$root/etc/initramfs-tools/hooks/cordi-virt" <<'HOOK'
#!/bin/sh
set -eu
[ "${1:-}" != prereqs ] || exit 0
rm -f "${DESTDIR:?}/usr/lib/udev/hwdb.bin"
HOOK
chmod 755 "$root/etc/initramfs-tools/hooks/cordi-virt"
chroot "$root" mkinitramfs -o /initrd "$kver"
mv "$root/initrd" "$out/initrd"
lsinitramfs "$out/initrd" > /tmp/initrd-files
grep -E 'virtio|ext4|pci-host' /tmp/initrd-files
grep -Fq '/60-persistent-storage.rules' /tmp/initrd-files
if grep -Fq '/udev/hwdb.bin' /tmp/initrd-files; then
    echo 'Unexpected duplicate udev database in the early boot image' >&2
    exit 1
fi
stat -c 'Boot initrd: %s bytes' "$out/initrd"
python3 - "$root/boot/vmlinuz-$kver" "$out/kernel" <<'PY'
from pathlib import Path
import gzip,sys
image=Path(sys.argv[1]).read_bytes()
if image.startswith(b'\x1f\x8b'):
    image=gzip.decompress(image)
if image[56:60] != b'ARM\x64':
    sys.exit('Expected a raw ARM64 Linux Image')
Path(sys.argv[2]).write_bytes(image)
PY
rm -f "$root"/boot/{vmlinuz,initrd.img}-* "$root"/{initrd.img,vmlinuz}*
# mkfs.ext4 -d stores whole-second directory mtimes. Fontconfig also
# compares nanoseconds. Without this step IceWM, XTerm and GTK can each
# rescan every font at the same time on the emulated CPU at first login.
chroot "$root" python3 -I - <<'PY'
import os
# Poppler's five CMap directories are reached by links from fonts/cmap.
# Fontconfig caches those targets too. Visit each directory only once.
seen = set()
for root in ('/usr/share/fonts', '/usr/local/share/fonts'):
    for path, children, _ in os.walk(root, followlinks=True):
        info = os.stat(path)
        key = info.st_dev, info.st_ino
        if key in seen:
            children.clear()
            continue
        seen.add(key)
        seconds = info.st_mtime_ns // 1_000_000_000
        os.utime(path, ns=(info.st_atime_ns, seconds * 1_000_000_000))
PY
chroot "$root" fc-cache --system-only --force
chroot "$root" dpkg-query -W -f='${binary:Package}\t${Version}\n' > /out/packages.txt
du -sh "$root"
# Keep a directory-form userspace for PRoot. The APK bundles this archive
# separately from the AVF ext4 image, so PRoot can use ordinary writable files.
tar --numeric-owner --sort=name --mtime='UTC 1970-01-01' -C "$root" -cf /out/proot-rootfs.tar .
truncate -s 4G /out/root.img
mkfs.ext4 -q -F -m 1 -L cordiroot -d "$root" /out/root.img
e2fsck -fn /out/root.img
echo "$kver" > /out/kernel-version
