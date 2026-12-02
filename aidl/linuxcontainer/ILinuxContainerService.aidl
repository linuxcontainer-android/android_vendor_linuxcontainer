// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

import linuxcontainer.ContainerConfig;
import linuxcontainer.ContainerState;
import linuxcontainer.ContainerUser;
import linuxcontainer.DiskUsage;
import linuxcontainer.FileEntry;
import linuxcontainer.ILinuxContainerCallback;
import linuxcontainer.TerminalSession;

/**
 * Linux environments in containers (linuxcontainerd), in the spirit of AVF
 * but without virtualization: the containers share the kernel of Android.
 * Callers need linuxcontainer.permission.MANAGE_LINUX_CONTAINERS. Errors are
 * ServiceSpecificExceptions with the codes below.
 */
interface ILinuxContainerService {
    const int ERROR_NO_SUCH_CONTAINER = 1;
    const int ERROR_INVALID_STATE = 2;
    const int ERROR_START_FAILED = 3;
    const int ERROR_TERMINAL_FAILED = 4;
    const int ERROR_EXISTS = 5;
    const int ERROR_CREATE_FAILED = 6;
    const int ERROR_FILE = 7;
    const int ERROR_RESIZE_FAILED = 8;
    /** A change of the users failed: the message is what the tools of the container said. */
    const int ERROR_USERS = 9;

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

    /** The space of a container. */
    DiskUsage getDiskUsage(@utf8InCpp String name);

    /*
     * Changes the size of the filesystem of a stopped container, larger or
     * smaller (ERROR_RESIZE_FAILED if its files do not fit). Takes a while:
     * the filesystem is checked first.
     */
    void resizeContainer(@utf8InCpp String name, long sizeBytes);

    /** Deletes a stopped container, with all its files. */
    void deleteContainer(@utf8InCpp String name);

    /** The settings of a container, with the defaults in place. */
    ContainerConfig getConfig(@utf8InCpp String name);

    /**
     * Changes the settings of a container: the limits apply at once (to a
     * running container too), the init at its next start.
     */
    void setConfig(@utf8InCpp String name, in ContainerConfig config);

    /*
     * The files of a running container, for its user: paths are absolute in
     * the container (symbolic links resolve within it), and every operation
     * has the rights of the user, not of root.
     */

    /** The entries of a directory. */
    FileEntry[] listFiles(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String path);

    FileEntry statFile(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String path);

    /** Opens a file: mode as ParcelFileDescriptor.parseMode takes it ("r", "w", "rw", "wt", "wa"). */
    ParcelFileDescriptor openFile(@utf8InCpp String name, @utf8InCpp String user,
            @utf8InCpp String path, @utf8InCpp String mode);

    /** Creates an empty file or a directory, which must not exist. */
    void createFile(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String path,
            boolean directory);

    /** Deletes a file, or a directory with all it holds. */
    void deleteFile(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String path);

    void renameFile(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String from,
            @utf8InCpp String to);

    /**
     * The Wayland display of a running container: the listening socket of
     * /run/lcf/wayland-0 in it (WAYLAND_DISPLAY in its login shells), for the
     * compositor to accept its clients on. It goes when the container stops.
     */
    ParcelFileDescriptor openDisplay(@utf8InCpp String name);
    /**
     * The display for desktops of a running container, /run/lcf/wayland-desktop
     * in it: a compositor (KWin, labwc...) runs nested on it, as one window
     * that shows its whole desktop, 1:1 with the pixels of the screen.
     */
    ParcelFileDescriptor openDesktopDisplay(@utf8InCpp String name);

    /*
     * The users of a container with a home in /home, by uid: read from it
     * while it runs, as last seen otherwise (empty if never seen running).
     */
    @utf8InCpp String[] listUsers(@utf8InCpp String name);

    /*
     * The users of a running container (as listUsers), whether they administer
     * it and their passwords. The changes run the tools of its distribution
     * (useradd or the adduser of BusyBox, chpasswd, usermod or addgroup...) as
     * its root; the password of a user goes to chpasswd, never on a command
     * line. ERROR_INVALID_STATE if the container is not running.
     */
    ContainerUser[] getUsers(@utf8InCpp String name);

    /** A new user with a home; its password (none if empty); an administrator if admin. */
    void addUser(@utf8InCpp String name, @utf8InCpp String user, @utf8InCpp String password,
            boolean admin);

    /** The password of a user, root included (none if empty). */
    void setUserPassword(@utf8InCpp String name, @utf8InCpp String user,
            @utf8InCpp String password);

    /** Adds the user to the group of the administrators, or removes it from it. */
    void setUserAdmin(@utf8InCpp String name, @utf8InCpp String user, boolean admin);

    /** Deletes a user and its home. */
    void deleteUser(@utf8InCpp String name, @utf8InCpp String user);

    void registerCallback(ILinuxContainerCallback callback);
    void unregisterCallback(ILinuxContainerCallback callback);

    /*
     * The containers on or off (persist.linuxcontainer.enabled). Off, the
     * service lists none and runs none: turning them off stops them all.
     */
    boolean isEnabled();
    void setEnabled(boolean enabled);
}
