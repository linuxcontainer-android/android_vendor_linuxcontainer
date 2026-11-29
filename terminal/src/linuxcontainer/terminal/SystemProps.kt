// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

/** The system properties: what the device configures (ro.linuxcontainer.*). */
object SystemProps {
    init {
        System.loadLibrary("linuxterminal_jni")
    }

    /** The value of a property, empty if unset (or not readable). */
    fun get(name: String): String = nativeGet(name)

    @JvmStatic private external fun nativeGet(name: String): String
}
