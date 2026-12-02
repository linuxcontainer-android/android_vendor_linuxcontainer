// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** The network of a container. */
@Backing(type="byte")
enum Network {
    /** Android's. */
    SHARED,
    /** None: its loopback only. */
    ISOLATED,
    /** Its own, behind Android's, as a tethered device. */
    PRIVATE,
}
