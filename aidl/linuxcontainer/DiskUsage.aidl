// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** The space of a container, in bytes. */
parcelable DiskUsage {
    /** What its image takes on the device: it grows as files are written. */
    long usedBytes;
    /** The size of its filesystem. */
    long sizeBytes;
}
