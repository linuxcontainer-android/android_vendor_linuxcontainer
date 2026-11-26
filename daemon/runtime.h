#pragma once

namespace linuxcontainer {

/* linuxcontainerd --init ROOTFS HOSTNAME READY_FD: PID 1 of a container */
int RunContainerInit(int argc, char** argv);

/*
 * linuxcontainerd --attach INIT_PID PTS USER [COMMAND]: a login session in a
 * container, or COMMAND run by USER
 */
int RunAttach(int argc, char** argv);

/*
 * linuxcontainerd --extract IMAGE MOUNTPOINT: fills the image of a new
 * container with the root filesystem read as a tar archive from stdin
 */
int RunExtract(int argc, char** argv);

}  // namespace linuxcontainer
