package org.linuxtabp11.linuxcontainer;

import org.linuxtabp11.linuxcontainer.ContainerConfig;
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
    const int ERROR_EXISTS = 5;
    const int ERROR_CREATE_FAILED = 6;

    /** Names of the installed containers. */
    @utf8InCpp String[] listContainers();

    ContainerState getState(@utf8InCpp String name);

    /** Starts the container and returns once it is running. */
    void start(@utf8InCpp String name);

    /** Stops the container, ending all its processes. */
    void stop(@utf8InCpp String name);

    /**
     * Opens a login session for user in the running container, on a new
     * pseudo-terminal of cols x rows characters; with a command, the session
     * runs it (with sh -c for root, su -c for another user) instead.
     */
    TerminalSession openTerminal(@utf8InCpp String name, @utf8InCpp String user,
            @nullable @utf8InCpp String command, int cols, int rows);

    /**
     * Creates a container from its root filesystem, a tar archive read from
     * rootfs (uncompressed: the caller decompresses it), in an image of
     * sizeBytes (sparse: it takes only what the files use). The container is
     * stopped, with no users but those of the archive.
     */
    void createContainer(@utf8InCpp String name, in ParcelFileDescriptor rootfs, long sizeBytes);

    /** Deletes a stopped container, with all its files. */
    void deleteContainer(@utf8InCpp String name);

    /** The settings of a container, with the defaults in place. */
    ContainerConfig getConfig(@utf8InCpp String name);

    /**
     * Changes the settings of a container: the limits apply at once (to a
     * running container too), the init at its next start.
     */
    void setConfig(@utf8InCpp String name, in ContainerConfig config);

    void registerCallback(ILinuxContainerCallback callback);
    void unregisterCallback(ILinuxContainerCallback callback);
}
