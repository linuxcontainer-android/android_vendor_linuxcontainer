// SPDX-License-Identifier: Apache-2.0
// The one thing of a pseudo-terminal Java cannot do: set its window size.

#include <errno.h>
#include <jni.h>
#include <sys/ioctl.h>
#include <termios.h>

extern "C" JNIEXPORT jint JNICALL
Java_org_linuxtabp11_linuxcontainer_terminal_ContainerPty_nativeSetWindowSize(
        JNIEnv*, jclass, jint fd, jint rows, jint columns) {
    struct winsize ws = {};
    ws.ws_row = static_cast<unsigned short>(rows);
    ws.ws_col = static_cast<unsigned short>(columns);
    return ioctl(fd, TIOCSWINSZ, &ws) == 0 ? 0 : errno;
}
