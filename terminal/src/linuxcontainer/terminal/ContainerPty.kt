// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.os.ParcelFileDescriptor
import android.util.Log
import com.termux.terminal.TerminalSession
import java.io.FileDescriptor
import java.io.IOException

/** The master side of a terminal session of a container, as linuxcontainerd gives it. */
class ContainerPty(private val pty: ParcelFileDescriptor) : TerminalSession.Pty {
    override fun getFileDescriptor(): FileDescriptor = pty.fileDescriptor

    override fun setWindowSize(rows: Int, columns: Int) {
        if (nativeSetWindowSize(pty.fd, rows, columns) != 0) Log.w(TAG, "TIOCSWINSZ failed")
    }

    override fun close() {
        try {
            pty.close()
        } catch (e: IOException) {
            Log.w(TAG, "close", e)
        }
    }

    companion object {
        private const val TAG = "LinuxTerminal"

        init {
            System.loadLibrary("linuxterminal_jni")
        }

        /* A static native method of ContainerPty, as the library names it */
        @JvmStatic
        private external fun nativeSetWindowSize(fd: Int, rows: Int, columns: Int): Int
    }
}
