// SPDX-License-Identifier: Apache-2.0
// What Java cannot do: set the window size of a pseudo-terminal, and read the
// system properties (the configuration of the device).

#include <errno.h>
#include <jni.h>
#include <sys/ioctl.h>
#include <sys/system_properties.h>
#include <termios.h>

extern "C" JNIEXPORT jint JNICALL
Java_linuxcontainer_terminal_ContainerPty_nativeSetWindowSize(
        JNIEnv*, jclass, jint fd, jint rows, jint columns) {
    struct winsize ws = {};
    ws.ws_row = static_cast<unsigned short>(rows);
    ws.ws_col = static_cast<unsigned short>(columns);
    return ioctl(fd, TIOCSWINSZ, &ws) == 0 ? 0 : errno;
}

extern "C" JNIEXPORT jstring JNICALL
Java_linuxcontainer_terminal_SystemProps_nativeGet(JNIEnv* env, jclass, jstring jname) {
    const char* name = env->GetStringUTFChars(jname, nullptr);
    char value[PROP_VALUE_MAX] = {};
    __system_property_get(name, value);
    env->ReleaseStringUTFChars(jname, name);
    return env->NewStringUTF(value);
}
