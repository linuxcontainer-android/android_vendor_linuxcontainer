package org.linuxtabp11.linuxcontainer;

/** The settings of a container (getConfig gives them with the defaults in place). */
parcelable ContainerConfig {
    /** Init: systemd (the one of the image) instead of the minimal init of the service. */
    boolean systemd;
    /** Memory limit of the whole container, in bytes. */
    long memoryMaxBytes;
    /** Swap (zram) limit, in bytes. */
    long swapMaxBytes;
    /** Most processes and threads. */
    int pidsMax;
}
