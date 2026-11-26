# SPDX-License-Identifier: Apache-2.0
# First start of a new container (run as root, in a terminal tab): sudo and a
# user who may use it without password (the sessions are opened by the
# Terminal, not by a login). The distribution is the one of /etc/os-release,
# or BusyBox for the images that are only that. The user name comes in
# USER_NAME.
set -e
: "${USER_NAME:=user}"
ID=
ID_LIKE=
PRETTY_NAME=
[ -r /etc/os-release ] && . /etc/os-release
if [ -z "$ID" ] && [ -x /bin/busybox ]; then
    ID=busybox
    PRETTY_NAME=BusyBox
fi
family="$ID $ID_LIKE"
echo "Setting up ${PRETTY_NAME:-this system} for $USER_NAME"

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
*busybox*)
    # Nothing but BusyBox: the files of the users, and no package manager (no sudo)
    [ -e /etc/passwd ] || echo "root:x:0:0:root:/root:/bin/sh" > /etc/passwd
    [ -e /etc/group ] || printf 'root:x:0:\nwheel:x:10:root\n' > /etc/group
    if [ ! -e /etc/shadow ]; then
        echo "root::0:0:99999:7:::" > /etc/shadow
        chmod 600 /etc/shadow
    fi
    mkdir -p /home
    chmod 755 /home
    # su is an applet of BusyBox: it needs the binary setuid (the other applets
    # drop the privileges themselves)
    chmod 4755 /bin/busybox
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
    if have useradd; then
        useradd -m -s "$shell" -G "$group" "$USER_NAME"
    else
        adduser -D -s "$shell" "$USER_NAME"
        addgroup "$USER_NAME" "$group"
    fi
fi
passwd -d "$USER_NAME" >/dev/null 2>&1 || true
if have sudo; then
    mkdir -p /etc/sudoers.d
    echo "$USER_NAME ALL=(ALL) NOPASSWD: ALL" > "/etc/sudoers.d/90-$USER_NAME"
    chmod 440 "/etc/sudoers.d/90-$USER_NAME"
    echo "Done: $USER_NAME can use sudo."
else
    echo "Done: no sudo here; su gives root (it has no password)."
fi
