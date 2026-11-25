#pragma once

namespace linuxcontainer {

/* linuxcontainerd --init ROOTFS HOSTNAME READY_FD: PID 1 of a container */
int RunContainerInit(int argc, char** argv);

/* linuxcontainerd --attach INIT_PID PTS USER: a login session in a container */
int RunAttach(int argc, char** argv);

}  // namespace linuxcontainer
