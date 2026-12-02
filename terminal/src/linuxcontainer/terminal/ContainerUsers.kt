// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerCallback
import linuxcontainer.ILinuxContainerService

/**
 * The Linux users of a container, managed with the tools of its
 * distribution (useradd, or the adduser of BusyBox; chpasswd; the group of
 * the administrators, sudo or wheel), as root in it. Blocking: off the main
 * thread. The container starts if it is stopped.
 */
object ContainerUsers {
    /** A user with a home, whether it administers the container, and its password. */
    class User(val name: String, val admin: Boolean, val password: Password = Password.UNKNOWN)

    enum class Password { SET, NONE, LOCKED, UNKNOWN }

    /** Its command failed: its exit status, and what it said. */
    class Failed(message: String) : IOException(message)

    /* The rule of the service (ValidUser): the names useradd accepts by default */
    val NAME = Regex("[a-z_][a-z0-9_.-]{0,31}")

    fun validName(name: String): Boolean = NAME.matches(name)

    /* The group of the administrators, the first the container has */
    private const val ADMIN_GROUP =
        "g=; for x in sudo wheel admin; do grep -q \"^\$x:\" /etc/group && { g=\$x; break; }; done; "

    fun list(service: ILinuxContainerService, container: String): List<User> {
        val names = service.listUsers(container).toList()
        if (names.isEmpty()) return emptyList()
        /* Per user: administrator (1/0), and its password: set, none (empty), locked (!, *) */
        val (_, out) = run(service, container,
                "for u in ${names.joinToString(" ")}; do " +
                    "a=0; id -nG \"\$u\" 2>/dev/null | tr ' ' '\\n' | grep -qxE 'sudo|wheel|admin' && a=1; " +
                    "p=\$(grep \"^\$u:\" /etc/shadow | cut -d: -f2); " +
                    "case \"\$p\" in '') s=none;; '!'*|'*'*) s=locked;; *) s=set;; esac; " +
                    "echo \"user \$u \$a \$s\"; done")
        val info = out.lines().mapNotNull { line ->
            val f = line.trim().split(" ")
            if (f.size == 4 && f[0] == "user") f[1] to f else null
        }.toMap()
        return names.map { n ->
            val f = info[n]
            val password = when (f?.get(3)) {
                "set" -> Password.SET
                "none" -> Password.NONE
                "locked" -> Password.LOCKED
                else -> Password.UNKNOWN
            }
            User(n, f?.get(2) == "1", password)
        }
    }

    /** A new user, with its home, its password (none if empty) and, if ADMIN, administrator. */
    fun add(service: ILinuxContainerService, container: String, name: String, password: String,
            admin: Boolean) {
        require(validName(name))
        val script = StringBuilder()
            .append("set -e; ")
            .append("if command -v useradd >/dev/null; then ")
            .append("s=/bin/sh; [ -x /bin/bash ] && s=/bin/bash; useradd -m -s \$s $name; ")
            .append("else adduser -D $name; fi")
        if (password.isNotEmpty()) script.append("; ").append(PASSWORD.replace("NAME", name))
        if (admin) script.append("; ").append(ADMIN_ADD.replace("NAME", name))
        check(run(service, container, script.toString(),
                if (password.isNotEmpty()) password + "\n" else ""), password)
    }

    fun setPassword(service: ILinuxContainerService, container: String, name: String,
                    password: String) {
        require(validName(name))
        check(run(service, container, "set -e; " + PASSWORD.replace("NAME", name),
                password + "\n"), password)
    }

    /** The password of root (as for any user: chpasswd). */
    fun setRootPassword(service: ILinuxContainerService, container: String, password: String) {
        check(run(service, container, "set -e; " + PASSWORD.replace("NAME", "root"),
                password + "\n"), password)
    }

    fun setAdmin(service: ILinuxContainerService, container: String, name: String, admin: Boolean) {
        require(validName(name))
        check(run(service, container, "set -e; " +
                (if (admin) ADMIN_ADD else ADMIN_REMOVE).replace("NAME", name)), null)
    }

    fun delete(service: ILinuxContainerService, container: String, name: String) {
        require(validName(name))
        check(run(service, container,
                "userdel -r $name 2>/dev/null || deluser --remove-home $name"), null)
    }

    /* The password, read from the terminal (never on a command line) */
    private const val PASSWORD = "stty -echo; IFS= read -r p; printf '%s:%s\\n' NAME \"\$p\" | chpasswd"
    private const val ADMIN_ADD = ADMIN_GROUP +
        "[ -n \"\$g\" ] || { echo 'no group of administrators (sudo, wheel)'; exit 1; }; " +
        "usermod -aG \$g NAME 2>/dev/null || addgroup NAME \$g"
    private const val ADMIN_REMOVE = "for g in sudo wheel admin; do " +
        "if id -nG NAME | tr ' ' '\\n' | grep -qx \$g; then " +
        "gpasswd -d NAME \$g >/dev/null 2>&1 || delgroup NAME \$g; fi; done"

    private fun check(result: Pair<Int, String>, secret: String?) {
        val (status, out) = result
        if (status == 0) return
        /* What it said last, without the password (the terminal may have echoed it) */
        var said = out.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
        if (!secret.isNullOrEmpty()) said = said.replace(secret, "***")
        throw Failed(said.ifEmpty { "exit status $status" })
    }

    /*
     * A shell script as root in the container, on a terminal of its own:
     * INPUT is typed into it; its exit status, and what it wrote
     */
    private fun run(service: ILinuxContainerService, container: String, script: String,
                    input: String = ""): Pair<Int, String> {
        if (service.getState(container) != ContainerState.RUNNING) service.start(container)
        val lock = Any()
        var id = -1
        val ended = mutableMapOf<Int, Int>()
        val status = CompletableFuture<Int>()
        val callback = object : ILinuxContainerCallback.Stub() {
            override fun onStateChanged(name: String, state: Int) {}

            override fun onSessionEnded(sessionId: Int, st: Int) {
                synchronized(lock) {
                    if (sessionId == id) status.complete(st) else ended[sessionId] = st
                }
            }
        }
        service.registerCallback(callback)
        try {
            val session = service.openTerminal(container, "root", script, 200, 50)
            synchronized(lock) {
                id = session.id
                ended[id]?.let { status.complete(it) }
            }
            val pty: ParcelFileDescriptor = session.pty
            val out = StringBuilder()
            try {
                if (input.isNotEmpty()) FileOutputStream(pty.fileDescriptor).write(input.toByteArray())
                val stream = FileInputStream(pty.fileDescriptor)
                val buf = ByteArray(4096)
                while (true) {
                    val n = try {
                        stream.read(buf)
                    } catch (e: IOException) {
                        -1  // EIO: the terminal closed with the script
                    }
                    if (n < 0) break
                    out.append(String(buf, 0, n))
                }
            } finally {
                pty.close()
            }
            val st = status.get(60, TimeUnit.SECONDS)
            return ((st shr 8) and 0xff) to out.toString()
        } finally {
            service.unregisterCallback(callback)
        }
    }
}
