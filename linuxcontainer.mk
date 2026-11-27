# Linux Container Framework: Linux environments in containers for the apps.
# A product inherits this, and includes BoardConfigLinuxContainer.mk from its
# BoardConfig.mk:
#   $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)

# The container service, the Terminal app (terminal, Files, Wayland
# compositor), and the command line client for tests from the adb shell
PRODUCT_PACKAGES += \
    LinuxTerminal \
    linuxcontainerd
PRODUCT_PACKAGES_DEBUG += \
    lcctl

# Off until turned on in the developer options (persist.linuxcontainer.enabled)
PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.linuxcontainer.supported=true
