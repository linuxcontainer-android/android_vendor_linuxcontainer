// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** A file of a container, as listFiles and statFile give it. */
parcelable FileEntry {
    @utf8InCpp String name;
    boolean directory;
    long size;
    /** Last modification, in milliseconds since the epoch. */
    long mtimeMillis;
    /** Whether the user may write it (or, for a directory, create in it). */
    boolean writable;
}
