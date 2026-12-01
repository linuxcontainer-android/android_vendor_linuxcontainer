// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** A login session on a pseudo-terminal of a container. */
parcelable TerminalSession {
    /** Identifies the session in the callbacks. */
    int id;
    /**
     * Master side of the pseudo-terminal: read the output from it, write the
     * input to it, set its size with ioctl(TIOCSWINSZ).
     */
    ParcelFileDescriptor pty;
}
