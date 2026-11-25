#!/bin/bash
# build-debian.sh OUT.tar.gz [USER]: root filesystem of a Debian 13 (trixie) arm64 container for the
# Linux Container Framework (linuxcontainerd). Minimal system, apt, sudo, and a user (default "user")
# in the group sudo, without password (the session is opened by the service, not by a login).
# Needs mmdebstrap and arm64 emulation (qemu-user, binfmt): e.g. in a Debian toolbox,
#   toolbox run -c debian-13 sudo ./build-debian.sh debian.tar.gz
# Install on the tablet: extract as root into /data/linuxcontainer/debian/rootfs.
set -e
OUT=${1:?usage: build-debian.sh OUT.tar.gz [USER]}
USERNAME=${2:-user}

mmdebstrap --mode=auto --arch=arm64 --variant=minbase \
	--include=bash,bash-completion,sudo,locales,less,nano,ca-certificates,iproute2,iputils-ping,procps,util-linux,login,passwd,apt-utils,curl \
	--customize-hook='chroot "$1" sh -c "echo C.UTF-8 UTF-8 > /etc/locale.gen; echo en_US.UTF-8 UTF-8 >> /etc/locale.gen; locale-gen >/dev/null"' \
	--customize-hook="chroot \"\$1\" useradd -m -s /bin/bash -G sudo $USERNAME" \
	--customize-hook="echo '$USERNAME ALL=(ALL) NOPASSWD: ALL' > \"\$1/etc/sudoers.d/90-$USERNAME\"" \
	--customize-hook='chmod 440 "$1"/etc/sudoers.d/*' \
	--customize-hook='rm -f "$1"/etc/resolv.conf "$1"/etc/hostname' \
	trixie "$OUT" "deb http://deb.debian.org/debian trixie main" \
	"deb http://deb.debian.org/debian trixie-updates main" \
	"deb http://security.debian.org/debian-security trixie-security main"
ls -l "$OUT"
