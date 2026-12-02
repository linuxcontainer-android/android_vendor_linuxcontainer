// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

import linuxcontainer.Network;
import linuxcontainer.PortForward;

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
    /** Its network. Applies at the next start. */
    Network network = Network.SHARED;
    /**
     * Ports of Android forwarded to ports of the container, with a network of
     * its own. Applies at the next start.
     */
    PortForward[] ports = {};
}
