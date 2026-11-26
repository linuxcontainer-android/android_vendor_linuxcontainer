package org.linuxtabp11.linuxcontainer;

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
}
