// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <string>

namespace linuxcontainerd {

/*
 * The bridge of the private networks of the containers, in Android's network
 * namespace. The name is the one Android's virtual tethering serves when no
 * interface is named (naming one takes NETWORK_SETTINGS, which only the
 * platform has): Tethering gives it addresses, DHCP, DNS and NAT.
 */
constexpr char kBridge[] = "avf_tap_fixed";

/*
 * The private network of a container: a veth pair, HOST on the bridge in
 * Android's network namespace (both made and set up if needed), its peer
 * eth0 in the network namespace NETNS_FD of the container
 */
bool CreateContainerLink(const std::string& host, int netns_fd);

/* The loopback interface of the current network namespace, up */
bool LoopbackUp();

}  // namespace linuxcontainerd
