package org.linuxtabp11.linuxcontainer;

import org.linuxtabp11.linuxcontainer.ContainerState;
import org.linuxtabp11.linuxcontainer.ILinuxContainerCallback;
import org.linuxtabp11.linuxcontainer.TerminalSession;

/**
 * Linux environments in containers (linuxcontainerd), in the spirit of AVF
 * but without virtualization: the containers share the kernel of Android.
 * Callers need org.linuxtabp11.permission.MANAGE_LINUX_CONTAINERS. Errors are
 * ServiceSpecificExceptions with the codes below.
 */
interface ILinuxContainerService {
    const int ERROR_NO_SUCH_CONTAINER = 1;
    const int ERROR_INVALID_STATE = 2;
    const int ERROR_START_FAILED = 3;
    const int ERROR_TERMINAL_FAILED = 4;

    /** Names of the installed containers. */
    @utf8InCpp String[] listContainers();

    ContainerState getState(@utf8InCpp String name);

    /** Starts the container and returns once it is running. */
    void start(@utf8InCpp String name);

    /** Stops the container, ending all its processes. */
    void stop(@utf8InCpp String name);

    /**
     * Opens a login session for user in the running container, on a new
     * pseudo-terminal of cols x rows characters.
     */
    TerminalSession openTerminal(@utf8InCpp String name, @utf8InCpp String user, int cols, int rows);

    void registerCallback(ILinuxContainerCallback callback);
    void unregisterCallback(ILinuxContainerCallback callback);
}
