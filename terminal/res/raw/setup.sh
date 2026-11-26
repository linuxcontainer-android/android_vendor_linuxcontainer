# SPDX-License-Identifier: Apache-2.0
# First start of a new container (run as root, in a terminal tab): sudo and a
# user who may use it without password (the sessions are opened by the
# Terminal, not by a login). The distribution is the one of /etc/os-release.
# The user name comes in USER_NAME.
set -e
: "${USER_NAME:=user}"
. /etc/os-release
family="$ID $ID_LIKE"
echo "Setting up $PRETTY_NAME for $USER_NAME"

have() { command -v "$1" >/dev/null 2>&1; }

case "$family" in
*alpine*)
    apk update
    apk add sudo bash shadow
    group=wheel
    ;;
*debian*|*ubuntu*)
    export DEBIAN_FRONTEND=noninteractive
    have sudo || { apt-get update; apt-get install -y sudo; }
    group=sudo
    ;;
*fedora*|*rhel*|*centos*|*openeuler*)
    have sudo || dnf install -y sudo
    have useradd || dnf install -y shadow-utils
    group=wheel
    ;;
*arch*)
    pacman -Sy --noconfirm --needed sudo
    group=wheel
    ;;
*suse*)
    have sudo || zypper -n install sudo
    group=wheel
    ;;
*)
    echo "Unknown distribution: install sudo and create $USER_NAME yourself"
    exit 1
    ;;
esac

if ! id "$USER_NAME" >/dev/null 2>&1; then
    shell=/bin/sh
    [ -x /bin/bash ] && shell=/bin/bash
    useradd -m -s "$shell" -G "$group" "$USER_NAME"
fi
passwd -d "$USER_NAME" >/dev/null 2>&1 || true
mkdir -p /etc/sudoers.d
echo "$USER_NAME ALL=(ALL) NOPASSWD: ALL" > "/etc/sudoers.d/90-$USER_NAME"
chmod 440 "/etc/sudoers.d/90-$USER_NAME"
echo "Done: $USER_NAME can use sudo."
