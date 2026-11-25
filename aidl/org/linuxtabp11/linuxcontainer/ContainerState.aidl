package org.linuxtabp11.linuxcontainer;

/** State of a Linux container. */
@Backing(type="int")
enum ContainerState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}
