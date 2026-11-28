# Linux Container Framework: Linux environments in containers for the apps.
# A product inherits this, and includes BoardConfigLinuxContainer.mk from its
# BoardConfig.mk:
#   $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)

# The APEX (the container service, the Terminal app: terminal, Files,
# Wayland compositor), the default permissions of the app (not read from an
# APEX), and the command line client for tests from the adb shell
PRODUCT_PACKAGES += \
    linuxcontainer.framework \
    default-permissions-linuxterminal.xml
PRODUCT_PACKAGES_DEBUG += \
    lcctl

# Off until turned on in the Terminal app (persist.linuxcontainer.enabled)
PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.linuxcontainer.supported=true
