// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

/** The password of a user of a container, as its /etc/shadow says. */
@Backing(type="byte")
enum UserPassword {
    /** Not in /etc/shadow, or no /etc/shadow. */
    UNKNOWN,
    SET,
    /** Empty: no password asked. */
    NONE,
    /** Locked: no login with a password. */
    LOCKED,
}
