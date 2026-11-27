#pragma once

namespace linuxcontainerd {

/* linuxcontainerd --init ROOTFS HOSTNAME READY_FD: PID 1 of a container */
int RunContainerInit(int argc, char** argv);

/* What the init of a container is, as it reports it when ready */
enum InitKind : char {
    kInitMinimal = 1,  // the service's own
    kInitSystemd = 2,  // stops on SIGRTMIN+3
    kInitBusybox = 3,  // stops on SIGUSR2
    kInitOther = 4,    // OpenRC, sysvinit...: SIGTERM, then it is killed
};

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

}  // namespace linuxcontainerd
