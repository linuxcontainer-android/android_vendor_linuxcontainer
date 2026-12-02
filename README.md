# Linux Container Framework

Linux environments in containers for Android apps, in the spirit of AVF but
with containers instead of virtual machines: a system service
(`linuxcontainerd`, AIDL `linuxcontainer`) and the Terminal app: terminal
sessions, the containers (created from the images of linuxcontainers.org,
their settings, users, networks and disks), their files in Files, and a
Wayland compositor for their graphical programs and desktops.

## What is where

 - In the APEX `linuxcontainer.framework` (`apex/`), which carries the whole
   framework in one file:
    - the service (`daemon/`), a lazy service: it runs while it is used or a
      container runs; with its init script (`linuxcontainerd.rc`);
    - the Terminal app (`terminal/`, built as an APK and imported), with its
      privapp permissions;
    - `lcctl`, a command line client for tests: the interface of the service
      (`aidl/`) is not stable, they update together. It needs a root shell
      (`adb root`).

   It updates without a system update: `adb install
   linuxcontainer.framework.apex` and a reboot. An update must be signed with
   the key of the APEX on the device ([Signing](#signing)).
 - On the device, because an APEX cannot carry it (`linuxcontainer.mk`,
   `BoardConfigLinuxContainer.mk`):
    - the SELinux policy (`sepolicy/`), with its version
      (`ro.linuxcontainer.policy_version`: an update that needs a newer policy
      runs no container and says so);
    - the default permissions of the app;
    - in debug builds, `lcctl` in the PATH of the shell: only a link to the one
      of the APEX, `/apex/linuxcontainer.framework/bin/lcctl`, installed by the
      build, not by the APEX.
 - The data: `/data/misc/apexdata/linuxcontainer.framework`, the data
   directory apexd creates for the APEX (the images of the containers, ext4,
   and their settings).
 - Not part of a build: `rootfs/`, a script that makes the image of a Debian
   container on a PC.

The containers are off until turned on in the Terminal app (or with
`lcctl on`): a setting of the service, `persist.linuxcontainer.enabled`.

## In a product

    # device.mk
    $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)
    # BoardConfig.mk
    -include vendor/linuxcontainer/BoardConfigLinuxContainer.mk

A keyboard without a Meta (Super) key can give its programs another as
Meta, such as a key that switches the layout (the Terminal lets the user
choose another, or none):

    PRODUCT_SYSTEM_EXT_PROPERTIES += ro.linuxcontainer.meta_key=LANGUAGE_SWITCH

The APEX is built from the sources, or taken from a release: put the APEX
of the release in `prebuilt/linuxcontainer.framework.apex` and set, before
the inherit-product,

    LINUXCONTAINER_PREBUILT := true

The release keeps its signature, so its updates install on the device too.
The policy (`sepolicy/`) always comes from the sources: use those of the
release, with the policy version the APEX needs.

To get it, with the `system/sepolicy` it needs, copy
`manifests/linuxcontainer.xml` into `.repo/local_manifests/` of a LineageOS 24
checkout and run `repo sync`. That `system/sepolicy`, the branch
`lineage-24.0-linuxcontainer` of
<https://github.com/linuxcontainer-android/android_system_sepolicy>, has the
`linux_container_domain` attribute: the exemptions of the domains of the
framework from the rules on mounting, on executing their own files, on dac
and, within the user namespaces of the containers, on setting file
capabilities.

Optionally, the titles and icons of the Wayland windows in the captions of
desktop windowing need a patch of `frameworks/base` (WM Shell,
`linuxcontainer.window.CAPTION_FROM_TASK_DESCRIPTION`). After each
`repo sync`, from the top of the tree:

    vendor/linuxcontainer/patches/apply.sh

It commits the patch, and does nothing where it is applied already. The build
does not run it: it would change sources while the build reads them, and
`repo sync` would not find the checkout as it left it.

## Versions

 - Of the APEX (`apex/manifest.json`): raised with every release. apexd
   prefers the highest one, of the APEX of the system image and of the update.
 - Of the policy (`ro.linuxcontainer.policy_version` in `linuxcontainer.mk`,
   `kPolicyVersion` in the service): raised, in both, whenever the framework
   needs new rules, even if it works without them in part.

## Signing

The keys in `apex/` are development keys, as AOSP has for its APEXes: their
private part is public, so they protect nothing. Anyone can sign with them an
update that a device built with them accepts, and that runs with the
privileges of the framework. A build for real use replaces them, with keys
kept out of any repository. Three signatures, each replaced on its own:

 - the payload of the APEX (`apex_key`): Soong takes the files
   `linuxcontainer.framework.pem` and `linuxcontainer.framework.avbpubkey`
   from the directory of `PRODUCT_DEFAULT_DEV_CERTIFICATE` when they are
   there, and from `apex/` otherwise;
 - the container of the APEX and the Terminal app (certificates): overridden
   by name, to `android_app_certificate` modules of that directory:

       PRODUCT_CERTIFICATE_OVERRIDES += \
           linuxcontainer.framework:linuxcontainer.framework.container.certificate \
           LinuxTerminal:LinuxTerminal.app.certificate

To make the payload key:

    openssl genrsa -f4 4096 > linuxcontainer.framework.pem
    avbtool extract_public_key --key linuxcontainer.framework.pem \
        --output linuxcontainer.framework.avbpubkey

On LineageOS the directory is `vendor/lineage-priv/keys`, with the overrides
in its `keys.mk`. A build for a development device can keep the development
keys. To change the keys of a device, flash a system image with the new ones,
and first remove the updates of the APEX and of the app signed with the old
ones (the data of the containers stays).

## Containers and their networks

The containers are unprivileged: each has a user namespace of its own, its
ids 0-65535 being 2000000000 + a block of 100000 of the host. Its root is
root over the container only.

Each container has one of three networks (its settings, or `lcctl network`):

 - **shared**: Android's. Nothing to set up; its services cannot bind ports
   below 1024 (the network is not the container's), and the DNS is the
   service's, on 127.0.0.53.
 - **isolated**: none, its loopback only.
 - **private**: its own, eth0 on a bridge of Android that the virtual
   tethering of Android serves (addresses by DHCP, DNS, NAT to the network in
   use). The bridge has the name the tethering serves when none is given,
   `avf_tap_fixed`: on a device where the Terminal of AVF runs its virtual
   machines, both would want it.

With an isolated or a private network, ports of Android can be forwarded to
ports of the container (TCP; its settings, or `lcctl ports NAME 8080:80 2222:22`): the service listens on
Android's and connects to 127.0.0.1 of the container.

## What the device needs

 - Android 17 or later (API level 37): the APEX and the Terminal app
   install on nothing older;
 - a kernel with namespaces (user, mount, PID, UTS, IPC, cgroup, network),
   idmapped mounts on ext4 (5.12 or later), cgroup v2, loop devices, and,
   for private networks, veth and bridge;
 - for the GPU in the containers: a DRM render node (`/dev/dri/renderD128`)
   the containers' Mesa supports, and minigbm as the gralloc (the compositor
   wraps the programs' dmabufs in minigbm handles).
 - for updates of the APEX: apexd able to mount APEXes of /data. With
   userdata held directly by its filesystem (no metadata encryption device
   below it), set `apexd.config.use_fiemap=false`, or apexd's dm-linear on
   userdata fails with EBUSY.

## License

Apache License 2.0 (`LICENSE`). `terminal/termux/` is the terminal emulator
and view of Termux, under the same license; `terminal/jni/display/protocol/`
has Wayland protocols, with their own notices; the keymap
`terminal/res/raw/keymap_us.xkb` comes from xkeyboard-config
(`terminal/LICENSE.xkeyboard-config`). The launcher and toolbar icons from
Material Symbols (Apache 2.0) say so.
