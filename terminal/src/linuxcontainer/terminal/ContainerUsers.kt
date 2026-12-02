// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerService

/** The users of a container: the service lists and changes them (getUsers, addUser...). */
object ContainerUsers {
    /* The rule of the service (ValidUser): the names useradd accepts by default */
    val NAME = Regex("[a-z_][a-z0-9_.-]{0,31}")

    fun validName(name: String): Boolean = NAME.matches(name)

    /**
     * The service, with the container running, as its changes of the users
     * need: started if it is not. Blocking: off the main thread.
     */
    fun running(service: ILinuxContainerService, container: String): ILinuxContainerService {
        if (service.getState(container) != ContainerState.RUNNING) service.start(container)
        return service
    }
}
