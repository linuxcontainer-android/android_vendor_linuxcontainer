// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.ServiceSpecificException
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import linuxcontainer.ContainerState
import linuxcontainer.FileEntry
import linuxcontainer.ILinuxContainerService

/**
 * The files of the containers in Files (and in every app that opens or saves
 * documents): a root for each user of a container with a home. linuxcontainerd
 * does every operation as that user, within the container; a stopped
 * container is started. The files opened go to the other apps as proxy file
 * descriptors (appfuse), not as the descriptors of the service. Its methods
 * run on the binder threads of the provider: they may wait for the service.
 */
class ContainerDocumentsProvider : DocumentsProvider() {
    private lateinit var proxyHandler: Handler

    override fun onCreate(): Boolean {
        val thread = HandlerThread("LinuxTerminalFiles").apply { start() }
        proxyHandler = Handler(thread.looper)
        return true
    }

    /*
     * Document ids: CONTAINER/USER:/absolute/path, a root for each user of a
     * container with a home; the files as that user sees them. CONTAINER
     * alone (ids from before the users) is the user of the settings.
     */

    private fun user(): String = TerminalSettings(requireContext()).user()

    /* The container of a root */
    private fun nameOf(root: String) = root.substringBefore('/')

    /* The user of a root */
    private fun userOf(root: String) = if ('/' in root) root.substringAfter('/') else user()

    private fun homeOf(root: String) = "/home/" + userOf(root)

    private fun service(): ILinuxContainerService =
        ContainerService.on() ?: throw FileNotFoundException("Linux containers are off")

    /* The service, with the container of ROOT running */
    private fun running(root: String): ILinuxContainerService {
        val container = nameOf(root)
        val service = service()
        try {
            if (service.getState(container) != ContainerState.RUNNING) service.start(container)
        } catch (e: Exception) {
            throw notFound(container, e)
        }
        return service
    }

    /* A failure of the service as Files understands it */
    private inline fun <T> files(documentId: String, block: () -> T): T = try {
        block()
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: Exception) {
        throw notFound(documentId, e)
    }

    override fun queryRoots(projection: Array<String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val service = ContainerService.on() ?: return cursor
        try {
            for (name in service.listContainers()) {
                /* Its users with a home (as last seen running); the one of the settings first */
                val users = (listOf(user()) + service.listUsers(name)).distinct()
                for (u in users) {
                    val root = rootOf(name, u)
                    cursor.newRow()
                        .add(Root.COLUMN_ROOT_ID, root)
                        .add(Root.COLUMN_DOCUMENT_ID, docId(root, homeOf(root)))
                        .add(Root.COLUMN_TITLE, name)
                        .add(Root.COLUMN_SUMMARY, u)
                        .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                        .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or
                                Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "roots", e)
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor {
        val root = rootOfDoc(documentId)
        val path = pathOf(documentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        files(documentId) {
            addRow(cursor, root, path, running(root).statFile(nameOf(root), userOf(root), path))
        }
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?,
                                     sortOrder: String?): Cursor {
        val root = rootOfDoc(parentDocumentId)
        val path = pathOf(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        files(parentDocumentId) {
            for (e in running(root).listFiles(nameOf(root), userOf(root), path)) {
                addRow(cursor, root, child(path, e.name), e)
            }
        }
        cursor.setNotificationUri(requireContext().contentResolver,
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        return cursor
    }

    private fun addRow(cursor: MatrixCursor, root: String, path: String, e: FileEntry) {
        val home = homeOf(root) == path
        var flags = 0
        if (e.directory && e.writable) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        if (!e.directory && e.writable) flags = flags or Document.FLAG_SUPPORTS_WRITE
        if (e.writable && !home) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, docId(root, path))
            .add(Document.COLUMN_DISPLAY_NAME,
                    if (home) nameOf(root) + " · " + userOf(root) else e.name)
            .add(Document.COLUMN_MIME_TYPE, if (e.directory) Document.MIME_TYPE_DIR else mimeOf(e.name))
            .add(Document.COLUMN_SIZE, if (e.directory) null else e.size)
            .add(Document.COLUMN_LAST_MODIFIED, e.mtimeMillis)
            .add(Document.COLUMN_FLAGS, flags)
    }

    override fun getDocumentType(documentId: String): String {
        val root = rootOfDoc(documentId)
        val path = pathOf(documentId)
        return files(documentId) {
            val e = running(root).statFile(nameOf(root), userOf(root), path)
            if (e.directory) Document.MIME_TYPE_DIR else mimeOf(e.name)
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        rootOfDoc(parentDocumentId) == rootOfDoc(documentId) &&
            pathOf(documentId).startsWith(pathOf(parentDocumentId).trimEnd('/') + "/")
    } catch (e: FileNotFoundException) {
        false
    }

    override fun openDocument(documentId: String, mode: String,
                              signal: CancellationSignal?): ParcelFileDescriptor {
        val root = rootOfDoc(documentId)
        val path = pathOf(documentId)
        val file = files(documentId) {
            running(root).openFile(nameOf(root), userOf(root), path, mode)
        }
        return try {
            requireContext().getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.parseMode(mode), Proxy(file),
                        proxyHandler)
        } catch (e: IOException) {
            try {
                file.close()
            } catch (ignored: IOException) {
            }
            throw notFound(documentId, e)
        }
    }

    /* The other apps read and write the file of the service through this */
    private class Proxy(private val file: ParcelFileDescriptor) : ProxyFileDescriptorCallback() {
        override fun onGetSize(): Long = Os.fstat(file.fileDescriptor).st_size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
            Os.pread(file.fileDescriptor, data, 0, size, offset)
        } catch (e: InterruptedIOException) {
            throw ErrnoException("pread", OsConstants.EINTR)
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = try {
            Os.pwrite(file.fileDescriptor, data, 0, size, offset)
        } catch (e: InterruptedIOException) {
            throw ErrnoException("pwrite", OsConstants.EINTR)
        }

        override fun onFsync() = Os.fsync(file.fileDescriptor)

        override fun onRelease() {
            try {
                file.close()
            } catch (e: IOException) {
                Log.w(TAG, "close", e)
            }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String,
                                displayName: String): String {
        val root = rootOfDoc(parentDocumentId)
        val parent = pathOf(parentDocumentId)
        val base = displayName.replace('/', '_')
        val directory = mimeType == Document.MIME_TYPE_DIR
        val service = running(root)
        /* A name that exists gets a number, as Files expects */
        for (i in 0 until 100) {
            val path = child(parent, if (i == 0) base else numbered(base, i, directory))
            try {
                service.createFile(nameOf(root), userOf(root), path, directory)
                notifyChildren(parentDocumentId)
                return docId(root, path)
            } catch (e: ServiceSpecificException) {
                if (e.message?.contains("exists") != true) throw notFound(parentDocumentId, e)
            } catch (e: Exception) {
                throw notFound(parentDocumentId, e)
            }
        }
        throw FileNotFoundException("$displayName exists")
    }

    override fun deleteDocument(documentId: String) {
        val root = rootOfDoc(documentId)
        val path = pathOf(documentId)
        files(documentId) { running(root).deleteFile(nameOf(root), userOf(root), path) }
        notifyChildren(docId(root, parentOf(path)))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val root = rootOfDoc(documentId)
        val path = pathOf(documentId)
        val parent = parentOf(path)
        val to = child(parent, displayName.replace('/', '_'))
        files(documentId) { running(root).renameFile(nameOf(root), userOf(root), path, to) }
        notifyChildren(docId(root, parent))
        return docId(root, to)
    }

    private fun notifyChildren(parentDocumentId: String) {
        requireContext().contentResolver.notifyChange(
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId), null)
    }

    companion object {
        private const val TAG = "LinuxTerminal"
        const val AUTHORITY = "linuxcontainer.terminal.documents"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_ICON, Root.COLUMN_FLAGS)
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

        private fun docId(root: String, path: String) = "$root:$path"

        private fun rootOf(container: String, user: String) = "$container/$user"

        private fun rootOfDoc(docId: String): String {
            val colon = docId.indexOf(':')
            if (colon <= 0) throw FileNotFoundException(docId)
            return docId.substring(0, colon)
        }

        private fun pathOf(docId: String): String {
            val colon = docId.indexOf(':')
            if (colon <= 0 || colon + 1 >= docId.length || docId[colon + 1] != '/') {
                throw FileNotFoundException(docId)
            }
            return docId.substring(colon + 1)
        }

        private fun parentOf(path: String): String {
            val slash = path.lastIndexOf('/')
            return if (slash <= 0) "/" else path.substring(0, slash)
        }

        private fun child(dir: String, name: String) = (if (dir == "/") "" else dir) + "/" + name

        private fun mimeOf(name: String): String {
            val dot = name.lastIndexOf('.')
            if (dot >= 0) {
                MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).lowercase(Locale.ROOT))
                    ?.let { return it }
            }
            return "application/octet-stream"
        }

        private fun numbered(name: String, n: Int, directory: Boolean): String {
            val dot = if (directory) -1 else name.lastIndexOf('.')
            return if (dot > 0) name.substring(0, dot) + " ($n)" + name.substring(dot)
                   else "$name ($n)"
        }

        private fun notFound(what: String, e: Exception): FileNotFoundException {
            Log.w(TAG, what, e)
            return FileNotFoundException(what + ": " + e.message).apply { initCause(e) }
        }
    }
}
