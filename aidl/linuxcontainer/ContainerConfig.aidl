// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** The settings of a container (getConfig gives them with the defaults in place). */
parcelable ContainerConfig {
    /**
     * Init: the one of the image (systemd, OpenRC, BusyBox...) instead of the
     * minimal init of the service.
     */
    boolean imageInit;
    /** Memory limit of the whole container, in bytes. */
    long memoryMaxBytes;
    /** Swap (zram) limit, in bytes. */
    long swapMaxBytes;
    /** Most processes and threads. */
    int pidsMax;
    /**
     * Its network: "shared" (Android's), "isolated" (none: loopback only) or
     * "private" (its own, behind Android's, as a tethered device). Applies at
     * the next start.
     */
    @utf8InCpp String network;
    /**
     * Ports of Android forwarded to ports of the container (TCP), with a
     * network of its own: "8080:80,2222:22". Applies at the next start.
     */
    @utf8InCpp String ports;
}
