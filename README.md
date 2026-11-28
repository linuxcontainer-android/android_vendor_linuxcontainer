# Linux Container Framework

Linux environments in containers for Android apps, in the spirit of AVF but
with containers instead of virtual machines: a system service
(`linuxcontainerd`, AIDL `linuxcontainer`), the Terminal app
(terminal sessions, container management, the containers' files in Files, a
Wayland compositor for their graphical programs), and `lcctl` for tests from
the adb shell (debug builds).

## What is where

 - `apex/`: the APEX `linuxcontainer.framework`, the whole framework in one
   file: the service (`linuxcontainerd`, a lazy service: it runs while it is
   used or a container runs) with its init script, and the Terminal app
   (`terminal/`, built as an APK and imported, with its privapp
   permissions). It updates without a system update:
   `adb install linuxcontainer.framework.apex` and a reboot. The keys in
   `apex/` are development keys: a release signs with its own, and the
   updates of an APEX must be signed with the key of the one on the device.
 - its data: `/data/misc/apexdata/linuxcontainer.framework`, the data
   directory apexd creates for the APEX (the images of the containers).
 - what stays on the device, because an APEX cannot carry it: the SELinux
   policy (`sepolicy/`), with its version (`ro.linuxcontainer.policy_version`:
   an update that needs a newer policy runs no container and says so), and
   the default permissions of the app.
 - the containers on or off: a setting of the service, turned on in the
   Terminal app (or `lcctl on`).
 - `lcctl`, for tests from the adb shell: in the APEX with the service (their
   interface is not stable, they update together), in the PATH of the shell
   through a link of system_ext (debug builds).

## In a product

    # device.mk
    $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)
    # BoardConfig.mk
    -include vendor/linuxcontainer/BoardConfigLinuxContainer.mk

The APEX is built from the sources, or taken from a release: put the APEX
of the release in `prebuilt/linuxcontainer.framework.apex` and set, before
the inherit-product,

    LINUXCONTAINER_PREBUILT := true

The release keeps its signature, so its updates install on the device too.
The policy (`sepolicy/`) always comes from the sources: use the tag of the
release, whose policy version the APEX needs.

It also needs, in the manifest:

 - a `system/sepolicy` with the `linux_container_domain` attribute (the
   exemptions of the container domains from the rules on mounting, executing
   their own files and dac);
 - optionally `frameworks/base` with the captions from the task description
   in WM Shell (`linuxcontainer.window.CAPTION_FROM_TASK_DESCRIPTION`), for
   the titles and icons of the Wayland windows.

## What the device needs

 - a kernel with namespaces (mount, PID, UTS, IPC), cgroup v2 and loop
   devices;
 - for the GPU in the containers: a DRM render node (`/dev/dri/renderD128`)
   the containers' Mesa supports, and minigbm as the gralloc (the compositor
   wraps the programs' dmabufs in minigbm handles).
 - for updates of the APEX: apexd able to mount APEXes of /data. With
   userdata held directly by its filesystem (no metadata encryption device
   below it), set `apexd.config.use_fiemap=false`, or apexd's dm-linear on
   userdata fails with EBUSY.
