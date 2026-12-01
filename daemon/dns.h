// SPDX-License-Identifier: Apache-2.0
#pragma once

namespace linuxcontainerd {

/* DNS of the containers on 127.0.0.53:53, answered by the resolver of Android */
void StartDnsProxy();

}  // namespace linuxcontainerd
