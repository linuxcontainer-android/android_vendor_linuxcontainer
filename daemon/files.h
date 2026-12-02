// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdint.h>
#include <sys/types.h>

#include <string>
#include <vector>

#include <aidl/linuxcontainer/ContainerUser.h>
#include <android-base/unique_fd.h>

namespace linuxcontainerd {

/* A file of a container */
struct FileInfo {
    std::string name;
    bool directory = false;
    int64_t size = 0;
    int64_t mtime_ms = 0;
    bool writable = false;
};

/*
 * Opens PATH in the container whose root is ROOT_FD, resolved within that
 * root (its links stay inside it, no magic links): the fd, or -errno
 */
int OpenInContainer(int root_fd, const std::string& path, int flags, mode_t mode = 0);

/*
 * Whether USER may be the name of a user of a container: the names useradd
 * accepts by default; never a path, an option or an id. The Terminal app
 * applies the same rule (ContainerUsers.NAME).
 */
bool ValidUser(const std::string& user);

/* uid and gid of USER in the container whose root is ROOT_FD (its /etc/passwd) */
bool LookupUser(int root_fd, const std::string& user, uid_t* uid, gid_t* gid);

/* The users of a container with a home in /home (its /etc/passwd), by uid */
std::vector<std::string> ListUsers(int root_fd);

/* The groups of the administrators a container has (sudo, wheel, admin), in that order */
struct AdminGroup {
    std::string name;
    std::vector<std::string> members;
};
std::vector<AdminGroup> ReadAdminGroups(int root_fd);

/* The path of the program NAME in the container (its sbin and bin), empty if it has none */
std::string FindProgram(int root_fd, const std::string& name);

/* The same users, whether they administer the container, and their passwords */
std::vector<::aidl::linuxcontainer::ContainerUser> ReadAccounts(int root_fd);

/*
 * The files of a container, seen by one of its users: paths are absolute in
 * the container, resolved within its root (ROOT_FD, the /proc/PID/root of its
 * init), symbolic links included; the calling thread has the user's file
 * system identity while the object lives. Methods return 0 or an errno.
 */
class UserFiles {
  public:
    UserFiles(int root_fd, uid_t uid, gid_t gid);
    ~UserFiles();
    /* Whether the thread has the user's identity: nothing may run as root otherwise */
    bool ok() const { return ok_; }
    UserFiles(const UserFiles&) = delete;
    UserFiles& operator=(const UserFiles&) = delete;

    int List(const std::string& path, std::vector<FileInfo>* entries);
    int Stat(const std::string& path, FileInfo* info);
    /* FLAGS: O_RDONLY / O_WRONLY / O_RDWR, with O_CREAT, O_TRUNC, O_APPEND */
    int Open(const std::string& path, int flags, android::base::unique_fd* fd);
    int Create(const std::string& path, bool directory);
    int Delete(const std::string& path);
    int Rename(const std::string& from, const std::string& to);

  private:
    int OpenParent(const std::string& path, android::base::unique_fd* dir, std::string* base);

    const int root_fd_;
    uid_t old_uid_;
    gid_t old_gid_;
    bool ok_ = false;
};

}  // namespace linuxcontainerd
