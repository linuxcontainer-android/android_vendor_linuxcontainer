// SPDX-License-Identifier: Apache-2.0
/*
 * File access to the containers for the apps (the Files app, through the
 * Terminal's documents provider). The service reaches a container's files
 * through /proc/PID/root of its init, and resolves every path with openat2
 * RESOLVE_IN_ROOT: ".." and symbolic links, absolute ones too, stay within
 * the container. Each operation runs with the file system identity of the
 * container's user (setfsuid, per thread, which also drops the file
 * capabilities of root), so permissions and owners are the user's.
 */
#include "files.h"

#include <algorithm>

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <stdio.h>
#include <string.h>
#include <sys/fsuid.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <android-base/parseint.h>
#include <android-base/strings.h>

#include <map>
#include <set>

namespace linuxcontainerd {

using ::aidl::linuxcontainer::ContainerUser;
using ::aidl::linuxcontainer::UserPassword;
using ::android::base::unique_fd;

int OpenInContainer(int root_fd, const std::string& path, int flags, mode_t mode) {
    if (root_fd < 0) return -EBADF;
    struct open_how how = {};
    how.flags = static_cast<uint64_t>(flags) | O_CLOEXEC;
    how.mode = (flags & O_CREAT) ? mode : 0;
    how.resolve = RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS;
    int fd = static_cast<int>(syscall(__NR_openat2, root_fd, path.c_str(), &how, sizeof(how)));
    return fd < 0 ? -errno : fd;
}

bool ValidUser(const std::string& user) {
    auto lower = [](char c) { return c >= 'a' && c <= 'z'; };
    if (user.empty() || user.size() > 32 || !(lower(user[0]) || user[0] == '_')) return false;
    for (char c : user)
        if (!lower(c) && !(c >= '0' && c <= '9') && c != '_' && c != '.' && c != '-') return false;
    return true;
}

namespace {

bool ValidPath(const std::string& path) {
    return !path.empty() && path[0] == '/' && path.find('\0') == std::string::npos &&
           path.size() < 4096;
}

/* Whether the user may write it: the access check of the effective (file system) identity */
bool Writable(int dir_fd, const char* name) {
    int flags = AT_EACCESS | AT_SYMLINK_NOFOLLOW | (*name ? 0 : AT_EMPTY_PATH);
    return syscall(__NR_faccessat2, dir_fd, name, W_OK, flags) == 0;
}

void FillInfo(const struct stat& st, FileInfo* info) {
    info->directory = S_ISDIR(st.st_mode);
    info->size = st.st_size;
    info->mtime_ms = static_cast<int64_t>(st.st_mtim.tv_sec) * 1000 + st.st_mtim.tv_nsec / 1000000;
}

/* Deletes NAME in DIR_FD, a directory with what it holds; links are not followed */
int DeleteAt(int dir_fd, const std::string& name) {
    struct stat st;
    if (fstatat(dir_fd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) < 0) return errno;
    if (!S_ISDIR(st.st_mode)) return unlinkat(dir_fd, name.c_str(), 0) < 0 ? errno : 0;
    int fd = openat(dir_fd, name.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno;
    DIR* dir = fdopendir(fd);
    if (!dir) {
        close(fd);
        return errno;
    }
    int err = 0;
    while (struct dirent* e = readdir(dir)) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if ((err = DeleteAt(dirfd(dir), e->d_name)) != 0) break;
    }
    closedir(dir);
    if (err) return err;
    return unlinkat(dir_fd, name.c_str(), AT_REMOVEDIR) < 0 ? errno : 0;
}

}  // namespace

namespace {

/* A file of the /etc of a container (passwd, group, shadow), empty if it has none */
std::string ReadEtc(int root_fd, const char* name) {
    int fd = OpenInContainer(root_fd, std::string("/etc/") + name, O_RDONLY);
    if (fd < 0) return "";
    std::string text;
    char buf[4096];
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf))) > 0 && text.size() < (1 << 20)) text.append(buf, n);
    close(fd);
    return text;
}

}  // namespace

std::vector<std::string> ListUsers(int root_fd) {
    std::vector<std::pair<uid_t, std::string>> users;
    for (const std::string& line : ::android::base::Split(ReadEtc(root_fd, "passwd"), "\n")) {
        std::vector<std::string> f = ::android::base::Split(line, ":");
        uid_t uid;
        if (f.size() >= 6 && ValidUser(f[0]) && ::android::base::ParseUint(f[2], &uid) &&
            uid >= 1000 && uid < 60000 && f[5].starts_with("/home/"))
            users.emplace_back(uid, f[0]);
    }
    std::sort(users.begin(), users.end());
    std::vector<std::string> names;
    for (auto& [uid, name] : users) names.push_back(name);
    return names;
}

std::vector<AdminGroup> ReadAdminGroups(int root_fd) {
    std::map<std::string, std::vector<std::string>> found;
    for (const std::string& line : ::android::base::Split(ReadEtc(root_fd, "group"), "\n")) {
        std::vector<std::string> f = ::android::base::Split(line, ":");
        if (f.size() < 4) continue;
        std::vector<std::string> members;
        for (const std::string& m : ::android::base::Split(f[3], ","))
            if (!m.empty()) members.push_back(m);
        found[f[0]] = members;
    }
    std::vector<AdminGroup> groups;
    for (const char* name : {"sudo", "wheel", "admin"})
        if (auto g = found.find(name); g != found.end()) groups.push_back({g->first, g->second});
    return groups;
}

std::string FindProgram(int root_fd, const std::string& name) {
    for (const char* dir : {"/usr/sbin/", "/usr/bin/", "/sbin/", "/bin/"}) {
        std::string path = dir + name;
        int fd = OpenInContainer(root_fd, path, O_PATH);
        if (fd < 0) continue;
        struct stat st;
        bool executable = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & S_IXUSR);
        close(fd);
        if (executable) return path;
    }
    return "";
}

std::vector<ContainerUser> ReadAccounts(int root_fd) {
    std::vector<ContainerUser> users;
    for (const std::string& name : ListUsers(root_fd)) users.push_back({.name = name});
    std::set<std::string> admins;
    for (const AdminGroup& g : ReadAdminGroups(root_fd))
        admins.insert(g.members.begin(), g.members.end());
    std::map<std::string, UserPassword> passwords;
    for (const std::string& line : ::android::base::Split(ReadEtc(root_fd, "shadow"), "\n")) {
        std::vector<std::string> f = ::android::base::Split(line, ":");
        if (f.size() < 2) continue;
        passwords[f[0]] = f[1].empty()                                  ? UserPassword::NONE
                          : f[1][0] == '!' || f[1][0] == '*'            ? UserPassword::LOCKED
                                                                         : UserPassword::SET;
    }
    for (ContainerUser& u : users) {
        u.admin = admins.count(u.name) != 0;
        if (auto p = passwords.find(u.name); p != passwords.end()) u.password = p->second;
    }
    return users;
}

bool LookupUser(int root_fd, const std::string& user, uid_t* uid, gid_t* gid) {
    std::string text = ReadEtc(root_fd, "passwd");
    if (text.empty()) return false;
    for (const std::string& line : ::android::base::Split(text, "\n")) {
        std::vector<std::string> f = ::android::base::Split(line, ":");
        if (f.size() >= 4 && f[0] == user && ::android::base::ParseUint(f[2], uid) &&
            ::android::base::ParseUint(f[3], gid))
            return true;
    }
    return false;
}

UserFiles::UserFiles(int root_fd, uid_t uid, gid_t gid) : root_fd_(root_fd) {
    old_gid_ = static_cast<gid_t>(setfsgid(gid));
    old_uid_ = static_cast<uid_t>(setfsuid(uid));
    /* setfsuid reports no failure: an invalid id leaves the current one, which it returns */
    ok_ = static_cast<uid_t>(setfsuid(static_cast<uid_t>(-1))) == uid &&
          static_cast<gid_t>(setfsgid(static_cast<gid_t>(-1))) == gid;
}

UserFiles::~UserFiles() {
    setfsuid(old_uid_);
    setfsgid(old_gid_);
}

int UserFiles::OpenParent(const std::string& path, unique_fd* dir, std::string* base) {
    if (!ValidPath(path)) return EINVAL;
    size_t slash = path.find_last_of('/');
    *base = path.substr(slash + 1);
    if (base->empty() || *base == "." || *base == "..") return EINVAL;
    int fd = OpenInContainer(root_fd_, slash == 0 ? "/" : path.substr(0, slash),
                             O_PATH | O_DIRECTORY);
    if (fd < 0) return -fd;
    dir->reset(fd);
    return 0;
}

int UserFiles::List(const std::string& path, std::vector<FileInfo>* entries) {
    if (!ValidPath(path)) return EINVAL;
    int fd = OpenInContainer(root_fd_, path, O_RDONLY | O_DIRECTORY);
    if (fd < 0) return -fd;
    DIR* dir = fdopendir(fd);
    if (!dir) {
        close(fd);
        return errno;
    }
    while (struct dirent* e = readdir(dir)) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        struct stat st;
        if (fstatat(dirfd(dir), e->d_name, &st, AT_SYMLINK_NOFOLLOW) < 0) continue;
        FileInfo info;
        info.name = e->d_name;
        if (S_ISLNK(st.st_mode)) {
            /* What a link points to, within the container */
            int target = OpenInContainer(root_fd_, path + "/" + e->d_name, O_PATH);
            if (target < 0 || fstat(target, &st) < 0) {
                if (target >= 0) close(target);
                continue;
            }
            close(target);
        }
        if (!S_ISDIR(st.st_mode) && !S_ISREG(st.st_mode)) continue;
        FillInfo(st, &info);
        info.writable = Writable(dirfd(dir), e->d_name);
        entries->push_back(std::move(info));
    }
    closedir(dir);
    return 0;
}

int UserFiles::Stat(const std::string& path, FileInfo* info) {
    if (!ValidPath(path)) return EINVAL;
    int fd = OpenInContainer(root_fd_, path, O_PATH);
    if (fd < 0) return -fd;
    struct stat st;
    int err = fstat(fd, &st) < 0 ? errno : 0;
    if (!err) {
        size_t slash = path.find_last_of('/');
        info->name = path.size() > 1 ? path.substr(slash + 1) : "/";
        FillInfo(st, info);
        info->writable = Writable(fd, "");
    }
    close(fd);
    return err;
}

int UserFiles::Open(const std::string& path, int flags, unique_fd* out) {
    if (!ValidPath(path)) return EINVAL;
    int fd = -ENOENT;
    if (flags & O_CREAT) {
        /* A new file has the usual modes (the umask of the service is 077) */
        fd = OpenInContainer(root_fd_, path, (flags & ~O_TRUNC) | O_EXCL, 0644);
        if (fd >= 0) fchmod(fd, 0644);
        if (fd == -EEXIST) fd = OpenInContainer(root_fd_, path, flags & ~O_CREAT);
    } else {
        fd = OpenInContainer(root_fd_, path, flags);
    }
    if (fd < 0) return -fd;
    struct stat st;
    if (fstat(fd, &st) < 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return EISDIR;
    }
    out->reset(fd);
    return 0;
}

int UserFiles::Create(const std::string& path, bool directory) {
    unique_fd dir;
    std::string base;
    if (int err = OpenParent(path, &dir, &base)) return err;
    if (directory) {
        if (mkdirat(dir.get(), base.c_str(), 0755) < 0) return errno;
        /* The umask of the service is 077 */
        fchmodat(dir.get(), base.c_str(), 0755, 0);
        return 0;
    }
    int fd = openat(dir.get(), base.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
                    0644);
    if (fd < 0) return errno;
    fchmod(fd, 0644);
    close(fd);
    return 0;
}

int UserFiles::Delete(const std::string& path) {
    unique_fd dir;
    std::string base;
    if (int err = OpenParent(path, &dir, &base)) return err;
    return DeleteAt(dir.get(), base);
}

int UserFiles::Rename(const std::string& from, const std::string& to) {
    unique_fd from_dir, to_dir;
    std::string from_base, to_base;
    if (int err = OpenParent(from, &from_dir, &from_base)) return err;
    if (int err = OpenParent(to, &to_dir, &to_base)) return err;
    return renameat2(from_dir.get(), from_base.c_str(), to_dir.get(), to_base.c_str(),
                     RENAME_NOREPLACE) < 0
                   ? errno
                   : 0;
}

}  // namespace linuxcontainerd
