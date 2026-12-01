// SPDX-License-Identifier: Apache-2.0
/*
 * The network interfaces of the containers, through rtnetlink: no ip tool on
 * Android to rely on.
 */
#include "net.h"

#include <errno.h>
#include <net/if.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <linux/if_link.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/veth.h>

#include <vector>

#include <android-base/logging.h>
#include <android-base/unique_fd.h>

namespace linuxcontainerd {

namespace {

using ::android::base::unique_fd;

/* A netlink request being built: header, ifinfomsg, then (nested) attributes */
class Request {
  public:
    Request(uint16_t type, uint16_t flags) {
        Grow(NLMSG_HDRLEN);
        Header()->nlmsg_type = type;
        Header()->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK | flags;
        Header()->nlmsg_seq = 1;
    }

    void Ifinfo(int index, unsigned flags, unsigned change) {
        size_t at = Grow(NLMSG_ALIGN(sizeof(ifinfomsg)));
        auto* ifi = reinterpret_cast<ifinfomsg*>(&buf_[at]);
        ifi->ifi_family = AF_UNSPEC;
        ifi->ifi_index = index;
        ifi->ifi_flags = flags;
        ifi->ifi_change = change;
    }

    void Attr(uint16_t type, const void* data, size_t len) {
        size_t at = Grow(RTA_SPACE(len));
        auto* rta = reinterpret_cast<rtattr*>(&buf_[at]);
        rta->rta_type = type;
        rta->rta_len = static_cast<uint16_t>(RTA_LENGTH(len));
        memcpy(RTA_DATA(rta), data, len);
    }

    void Str(uint16_t type, const std::string& s) { Attr(type, s.c_str(), s.size() + 1); }

    void U32(uint16_t type, uint32_t v) { Attr(type, &v, sizeof(v)); }

    /* A nested attribute: its length is set by End */
    size_t Begin(uint16_t type) {
        size_t at = Grow(RTA_SPACE(0));
        reinterpret_cast<rtattr*>(&buf_[at])->rta_type = type;
        return at;
    }

    void End(size_t at) {
        reinterpret_cast<rtattr*>(&buf_[at])->rta_len = static_cast<uint16_t>(buf_.size() - at);
    }

    /* Sends it; 0, or the error of the kernel */
    int Send() {
        Header()->nlmsg_len = static_cast<uint32_t>(buf_.size());
        unique_fd fd(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE));
        if (fd < 0) return errno;
        sockaddr_nl addr = {};
        addr.nl_family = AF_NETLINK;
        if (sendto(fd.get(), buf_.data(), buf_.size(), 0, reinterpret_cast<sockaddr*>(&addr),
                   sizeof(addr)) < 0)
            return errno;
        char reply[4096];
        ssize_t n = recv(fd.get(), reply, sizeof(reply), 0);
        if (n < static_cast<ssize_t>(NLMSG_HDRLEN)) return n < 0 ? errno : EPROTO;
        auto* h = reinterpret_cast<nlmsghdr*>(reply);
        if (h->nlmsg_type != NLMSG_ERROR) return 0;
        return -reinterpret_cast<nlmsgerr*>(NLMSG_DATA(h))->error;
    }

  private:
    size_t Grow(size_t len) {
        size_t at = buf_.size();
        buf_.resize(at + len, 0);
        return at;
    }
    nlmsghdr* Header() { return reinterpret_cast<nlmsghdr*>(buf_.data()); }

    std::vector<char> buf_;
};

int Up(int index) {
    Request r(RTM_NEWLINK, 0);
    r.Ifinfo(index, IFF_UP, IFF_UP);
    return r.Send();
}

/* The bridge, made if it is not there, up */
int EnsureBridge() {
    if (if_nametoindex(kBridge) == 0) {
        Request r(RTM_NEWLINK, NLM_F_CREATE | NLM_F_EXCL);
        r.Ifinfo(0, 0, 0);
        r.Str(IFLA_IFNAME, kBridge);
        size_t info = r.Begin(IFLA_LINKINFO);
        r.Str(IFLA_INFO_KIND, "bridge");
        r.End(info);
        if (int err = r.Send(); err && err != EEXIST) return err;
    }
    int index = static_cast<int>(if_nametoindex(kBridge));
    if (index == 0) return ENODEV;
    if (int err = Up(index)) return err;
    return 0;
}

}  // namespace

bool CreateContainerLink(const std::string& host, int netns_fd) {
    if (int err = EnsureBridge()) {
        LOG(ERROR) << "network: bridge " << kBridge << ": " << strerror(err);
        return false;
    }
    /* A pair left by a container that went away badly */
    if (int index = static_cast<int>(if_nametoindex(host.c_str()))) {
        Request r(RTM_DELLINK, 0);
        r.Ifinfo(index, 0, 0);
        r.Send();
    }
    Request r(RTM_NEWLINK, NLM_F_CREATE | NLM_F_EXCL);
    r.Ifinfo(0, 0, 0);
    r.Str(IFLA_IFNAME, host);
    r.U32(IFLA_MASTER, if_nametoindex(kBridge));
    size_t info = r.Begin(IFLA_LINKINFO);
    r.Str(IFLA_INFO_KIND, "veth");
    size_t data = r.Begin(IFLA_INFO_DATA);
    size_t peer = r.Begin(VETH_INFO_PEER);
    r.Ifinfo(0, 0, 0);
    r.Str(IFLA_IFNAME, "eth0");
    r.U32(IFLA_NET_NS_FD, static_cast<uint32_t>(netns_fd));
    r.End(peer);
    r.End(data);
    r.End(info);
    if (int err = r.Send()) {
        LOG(ERROR) << "network: veth " << host << ": " << strerror(err);
        return false;
    }
    if (int err = Up(static_cast<int>(if_nametoindex(host.c_str())))) {
        LOG(ERROR) << "network: " << host << " up: " << strerror(err);
        return false;
    }
    return true;
}

bool LoopbackUp() {
    unique_fd fd(socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0));
    ifreq ifr = {};
    strlcpy(ifr.ifr_name, "lo", sizeof(ifr.ifr_name));
    if (fd < 0 || ioctl(fd.get(), SIOCGIFFLAGS, &ifr) < 0) return false;
    ifr.ifr_flags |= IFF_UP;
    return ioctl(fd.get(), SIOCSIFFLAGS, &ifr) == 0;
}

}  // namespace linuxcontainerd
