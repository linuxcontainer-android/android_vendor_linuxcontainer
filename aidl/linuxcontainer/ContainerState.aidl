// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** State of a Linux container. */
@Backing(type="int")
enum ContainerState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}
