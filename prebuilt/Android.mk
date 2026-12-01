# SPDX-License-Identifier: Apache-2.0
# The framework from a release instead of the sources: the APEX of a
# release, put here as linuxcontainer.framework.apex (not in the
# repository), installed with LINUXCONTAINER_PREBUILT := true (see
# linuxcontainer.mk). It keeps the signature of the release: its updates
# must be signed with the same key. A make module, not a Soong one: Soong
# wants the file there even when the module is not used.
LOCAL_PATH := $(call my-dir)

ifneq ($(wildcard $(LOCAL_PATH)/linuxcontainer.framework.apex),)
include $(CLEAR_VARS)
LOCAL_MODULE := linuxcontainer.framework.prebuilt
LOCAL_LICENSE_KINDS := SPDX-license-identifier-Apache-2.0
LOCAL_LICENSE_CONDITIONS := notice
LOCAL_MODULE_CLASS := ETC
LOCAL_SRC_FILES := linuxcontainer.framework.apex
LOCAL_MODULE_STEM := linuxcontainer.framework.apex
LOCAL_MODULE_PATH := $(TARGET_OUT_SYSTEM_EXT)/apex
include $(BUILD_PREBUILT)
endif
