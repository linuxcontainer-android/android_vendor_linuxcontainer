// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** A TCP port of Android forwarded to one of a container. */
parcelable PortForward {
    /** 1-65535. */
    int hostPort;
    /** 1-65535. */
    int containerPort;
}
