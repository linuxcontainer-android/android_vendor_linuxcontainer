# SPDX-License-Identifier: Apache-2.0
# Linux Container Framework: Linux environments in containers for the apps.
# A product inherits this, and includes BoardConfigLinuxContainer.mk from its
# BoardConfig.mk:
#   $(call inherit-product-if-exists, vendor/linuxcontainer/linuxcontainer.mk)

# The APEX: the container service, the Terminal app (terminal, Files, Wayland
# compositor) and lcctl, the command line client for tests. From the sources,
# or from a release (LINUXCONTAINER_PREBUILT := true: the APEX of the release
# in prebuilt/linuxcontainer.framework.apex)
ifeq ($(LINUXCONTAINER_PREBUILT),true)
ifeq ($(wildcard vendor/linuxcontainer/prebuilt/linuxcontainer.framework.apex),)
$(error LINUXCONTAINER_PREBUILT: put the APEX of a release in vendor/linuxcontainer/prebuilt/linuxcontainer.framework.apex)
endif
PRODUCT_PACKAGES += linuxcontainer.framework.prebuilt
$(call soong_config_set_bool,linuxcontainer,prebuilt,true)
else
PRODUCT_PACKAGES += linuxcontainer.framework
endif

# The default permissions of the app, not read from an APEX
PRODUCT_PACKAGES += \
    default-permissions-linuxterminal.xml

# A link to the lcctl of the APEX, in the PATH of the shell
PRODUCT_PACKAGES_DEBUG += \
    lcctl

# Off until turned on in the Terminal app (persist.linuxcontainer.enabled)
PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.linuxcontainer.supported=true

# The version of the SELinux policy (sepolicy/) the device has: an update of
# the APEX can need rules the device does not have, and then says so. Raise
# it, with kPolicyVersion of the service, whenever the framework needs new
# rules (README.md, Versions).
PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.linuxcontainer.policy_version=1

# Of the device, set by its makefiles (optional): the key of its keyboard the
# Linux programs get as Meta (Super), when it has none, as the name of an
# Android key code (the Terminal app lets the user choose another):
#   PRODUCT_SYSTEM_EXT_PROPERTIES += ro.linuxcontainer.meta_key=LANGUAGE_SWITCH
