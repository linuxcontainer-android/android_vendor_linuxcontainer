# Linux Container Framework

Linux environments in containers for Android apps, in the spirit of AVF but
with containers instead of virtual machines: a system service
(`linuxcontainerd`, AIDL `org.linuxtabp11.linuxcontainer`), the Terminal app
(terminal sessions, container management, the containers' files in Files, a
Wayland compositor for their graphical programs), and `lcctl` for tests from
the adb shell (debug builds).

## In a product

    # device.mk
    $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)
    # BoardConfig.mk
    -include vendor/linuxcontainer/BoardConfigLinuxContainer.mk

It also needs, in the manifest:

 - a `system/sepolicy` with the `linux_container_domain` attribute (the
   exemptions of the container domains from the rules on mounting, executing
   their own files and dac);
 - `packages/apps/Settings` with the switch in the developer options;
 - optionally `frameworks/base` with the captions from the task description
   in WM Shell (`org.linuxtabp11.window.CAPTION_FROM_TASK_DESCRIPTION`), for
   the titles and icons of the Wayland windows.

## What the device needs

 - a kernel with namespaces (mount, PID, UTS, IPC), cgroup v2 and loop
   devices;
 - for the GPU in the containers: a DRM render node (`/dev/dri/renderD128`)
   the containers' Mesa supports, and minigbm as the gralloc (the compositor
   wraps the programs' dmabufs in minigbm handles).
