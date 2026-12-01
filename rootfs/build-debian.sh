#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# build-debian.sh OUT.img [USER]: root filesystem of a Debian 13 (trixie) arm64 container for the
# Linux Container Framework (linuxcontainerd), as the ext4 image the service mounts. Minimal system,
# apt, sudo, and a user (default "user") in the group sudo, without password (the session is opened
# by the service, not by a login).
# Needs mmdebstrap, e2fsprogs >= 1.47 and arm64 emulation (qemu-user, binfmt), e.g. in a Debian
# toolbox:
#   toolbox run -c debian-13 sudo ./build-debian.sh debian.img
# The image is just large enough (SIZE, default 512M): grow it on the tablet, where the added space
# stays sparse:
#   adb push debian.img /data/misc/apexdata/linuxcontainer.framework/debian.img
#   adb shell 'cd /data/misc/apexdata/linuxcontainer.framework && chmod 600 debian.img && truncate -s 4G debian.img &&
#              e2fsck -f -y debian.img && resize2fs debian.img'
set -e
OUT=${1:?usage: build-debian.sh OUT.img [USER]}
USERNAME=${2:-user}
SIZE=${SIZE:-512M}
# mke2fs reads the UTF-8 names of the archive only with a UTF-8 locale
export LANG=C.UTF-8 LC_ALL=C.UTF-8

TAR=$(mktemp --suffix=.tar)
trap 'rm -f "$TAR"' EXIT

mmdebstrap --mode=auto --arch=arm64 --variant=minbase \
	--include=bash,bash-completion,sudo,locales,less,nano,ca-certificates,iproute2,iputils-ping,procps,util-linux,login,passwd,apt-utils,curl \
	--customize-hook='chroot "$1" sh -c "echo C.UTF-8 UTF-8 > /etc/locale.gen; echo en_US.UTF-8 UTF-8 >> /etc/locale.gen; locale-gen >/dev/null"' \
	--customize-hook="chroot \"\$1\" useradd -m -s /bin/bash -G sudo $USERNAME" \
	--customize-hook="echo '$USERNAME ALL=(ALL) NOPASSWD: ALL' > \"\$1/etc/sudoers.d/90-$USERNAME\"" \
	--customize-hook='chmod 440 "$1"/etc/sudoers.d/*' \
	--customize-hook='rm -f "$1"/etc/resolv.conf "$1"/etc/hostname' \
	trixie "$TAR" "deb http://deb.debian.org/debian trixie main" \
	"deb http://deb.debian.org/debian trixie-updates main" \
	"deb http://security.debian.org/debian-security trixie-security main"

rm -f "$OUT"
mke2fs -q -F -t ext4 -L "$(basename "$OUT" .img)" -d "$TAR" "$OUT" "$SIZE"
e2fsck -f -n "$OUT" | tail -1
ls -l "$OUT"
