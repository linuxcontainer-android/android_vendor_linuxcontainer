package org.linuxtabp11.linuxcontainer;

import org.linuxtabp11.linuxcontainer.ContainerState;

/** Notifications of the container service. */
oneway interface ILinuxContainerCallback {
    void onStateChanged(@utf8InCpp String name, ContainerState state);
    /** The login process of a terminal session exited, with its wait status. */
    void onSessionEnded(int sessionId, int status);
}
