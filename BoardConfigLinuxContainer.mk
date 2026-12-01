# SPDX-License-Identifier: Apache-2.0
# Linux Container Framework: its SELinux policy (the service and the
# containers are system_ext domains). Included from the BoardConfig.mk of a
# device that inherits linuxcontainer.mk:
#   -include vendor/linuxcontainer/BoardConfigLinuxContainer.mk
SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += vendor/linuxcontainer/sepolicy
