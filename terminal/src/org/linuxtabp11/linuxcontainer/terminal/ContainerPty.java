// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.termux.terminal.TerminalSession;

import java.io.FileDescriptor;
import java.io.IOException;

/** The master side of a terminal session of a container, as linuxcontainerd gives it. */
final class ContainerPty implements TerminalSession.Pty {
    private static final String TAG = "LinuxTerminal";

    static {
        System.loadLibrary("linuxterminal_jni");
    }

    private final ParcelFileDescriptor mPty;

    ContainerPty(ParcelFileDescriptor pty) {
        mPty = pty;
    }

    @Override
    public FileDescriptor getFileDescriptor() {
        return mPty.getFileDescriptor();
    }

    @Override
    public void setWindowSize(int rows, int columns) {
        if (nativeSetWindowSize(mPty.getFd(), rows, columns) != 0) {
            Log.w(TAG, "TIOCSWINSZ failed");
        }
    }

    @Override
    public void close() {
        try {
            mPty.close();
        } catch (IOException e) {
            Log.w(TAG, "close", e);
        }
    }

    private static native int nativeSetWindowSize(int fd, int rows, int columns);
}
