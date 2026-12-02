// SPDX-License-Identifier: Apache-2.0
package linuxcontainer;

import linuxcontainer.UserPassword;

/** A user of a container with a home in /home. */
parcelable ContainerUser {
    @utf8InCpp String name;
    /** In the group of the administrators: sudo, wheel or admin. */
    boolean admin;
    UserPassword password = UserPassword.UNKNOWN;
}
