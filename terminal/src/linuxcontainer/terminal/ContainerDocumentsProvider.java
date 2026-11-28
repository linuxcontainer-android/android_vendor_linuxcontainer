// SPDX-License-Identifier: Apache-2.0

package linuxcontainer.terminal;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.ServiceManager;
import android.os.storage.StorageManager;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.webkit.MimeTypeMap;

import linuxcontainer.ContainerState;
import linuxcontainer.FileEntry;
import linuxcontainer.ILinuxContainerService;

import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * The files of the containers in Files (and in every app that opens or saves
 * documents): a root per container, the home of its user. linuxcontainerd
 * does every operation as that user, within the container; a stopped
 * container is started. The files opened go to the other apps as proxy file
 * descriptors (appfuse), not as the descriptors of the service.
 */
public class ContainerDocumentsProvider extends DocumentsProvider {
    private static final String TAG = "LinuxTerminal";
    static final String AUTHORITY = "linuxcontainer.terminal.documents";

    private static final String[] ROOT_COLUMNS = {
        Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
        Root.COLUMN_ICON, Root.COLUMN_FLAGS,
    };
    private static final String[] DOCUMENT_COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    };

    private Handler mProxyHandler;

    @Override
    public boolean onCreate() {
        HandlerThread thread = new HandlerThread("LinuxTerminalFiles");
        thread.start();
        mProxyHandler = new Handler(thread.getLooper());
        return true;
    }

    /*
     * Document ids: CONTAINER/USER:/absolute/path, a root for each user of a
     * container with a home; the files as that user sees them. CONTAINER
     * alone (ids from before the users) is the user of the settings.
     */

    private static String docId(String container, String path) {
        return container + ":" + path;
    }

    private static String containerOf(String docId) throws FileNotFoundException {
        int colon = docId.indexOf(':');
        if (colon <= 0) throw new FileNotFoundException(docId);
        return docId.substring(0, colon);
    }

    private static String pathOf(String docId) throws FileNotFoundException {
        int colon = docId.indexOf(':');
        if (colon <= 0 || colon + 1 >= docId.length() || docId.charAt(colon + 1) != '/') {
            throw new FileNotFoundException(docId);
        }
        return docId.substring(colon + 1);
    }

    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    private String user() {
        return new TerminalSettings(getContext()).user();
    }

    private static String rootOf(String container, String user) {
        return container + "/" + user;
    }

    /* The container of a root */
    private static String nameOf(String root) {
        int slash = root.indexOf('/');
        return slash < 0 ? root : root.substring(0, slash);
    }

    /* The user of a root */
    private String userOf(String root) {
        int slash = root.indexOf('/');
        return slash < 0 ? user() : root.substring(slash + 1);
    }

    private String homeOf(String root) {
        return "/home/" + userOf(root);
    }

    private ILinuxContainerService service() throws FileNotFoundException {
        ILinuxContainerService service = ContainerService.on();
        if (service == null) throw new FileNotFoundException("Linux containers are off");
        return service;
    }

    /* The service, with the container of ROOT running */
    private ILinuxContainerService running(String root) throws FileNotFoundException {
        String container = nameOf(root);
        ILinuxContainerService service = service();
        try {
            if (service.getState(container) != ContainerState.RUNNING) service.start(container);
        } catch (Exception e) {
            throw notFound(container, e);
        }
        return service;
    }

    private static FileNotFoundException notFound(String what, Exception e) {
        Log.w(TAG, what, e);
        FileNotFoundException f = new FileNotFoundException(what + ": " + e.getMessage());
        f.initCause(e);
        return f;
    }

    @Override
    public Cursor queryRoots(String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        ILinuxContainerService service = ContainerService.on();
        if (service == null) return cursor;
        try {
            for (String name : service.listContainers()) {
                /* Its users with a home (as last seen running); the one of the settings first */
                java.util.List<String> users = new java.util.ArrayList<>();
                users.add(user());
                for (String u : service.listUsers(name)) if (!users.contains(u)) users.add(u);
                for (String u : users) {
                    String root = rootOf(name, u);
                    cursor.newRow()
                            .add(Root.COLUMN_ROOT_ID, root)
                            .add(Root.COLUMN_DOCUMENT_ID, docId(root, homeOf(root)))
                            .add(Root.COLUMN_TITLE, name)
                            .add(Root.COLUMN_SUMMARY, u)
                            .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE
                                    | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "roots", e);
        }
        return cursor;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection)
            throws FileNotFoundException {
        String container = containerOf(documentId);
        String path = pathOf(documentId);
        MatrixCursor cursor = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        try {
            FileEntry e = running(container).statFile(nameOf(container), userOf(container), path);
            addRow(cursor, container, path, e);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(documentId, e);
        }
        return cursor;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection,
            String sortOrder) throws FileNotFoundException {
        String container = containerOf(parentDocumentId);
        String path = pathOf(parentDocumentId);
        MatrixCursor cursor = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        try {
            for (FileEntry e : running(container).listFiles(nameOf(container), userOf(container), path)) {
                addRow(cursor, container, ("/".equals(path) ? "" : path) + "/" + e.name, e);
            }
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(parentDocumentId, e);
        }
        cursor.setNotificationUri(getContext().getContentResolver(),
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId));
        return cursor;
    }

    private void addRow(MatrixCursor cursor, String container, String path, FileEntry e) {
        int flags = 0;
        if (e.directory && e.writable) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        if (!e.directory && e.writable) flags |= Document.FLAG_SUPPORTS_WRITE;
        if (e.writable && !homeOf(container).equals(path)) {
            flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        }
        String name = e.name;
        if (homeOf(container).equals(path)) name = nameOf(container) + " · " + userOf(container);
        cursor.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, docId(container, path))
                .add(Document.COLUMN_DISPLAY_NAME, name)
                .add(Document.COLUMN_MIME_TYPE, e.directory ? Document.MIME_TYPE_DIR : mimeOf(e.name))
                .add(Document.COLUMN_SIZE, e.directory ? null : e.size)
                .add(Document.COLUMN_LAST_MODIFIED, e.mtimeMillis)
                .add(Document.COLUMN_FLAGS, flags);
    }

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase());
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        String container = containerOf(documentId);
        String path = pathOf(documentId);
        try {
            FileEntry e = running(container).statFile(nameOf(container), userOf(container), path);
            return e.directory ? Document.MIME_TYPE_DIR : mimeOf(e.name);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(documentId, e);
        }
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        try {
            if (!containerOf(parentDocumentId).equals(containerOf(documentId))) return false;
            String parent = pathOf(parentDocumentId);
            String path = pathOf(documentId);
            return path.startsWith(parent.endsWith("/") ? parent : parent + "/");
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode,
            CancellationSignal signal) throws FileNotFoundException {
        String container = containerOf(documentId);
        String path = pathOf(documentId);
        ParcelFileDescriptor file;
        try {
            file = running(container).openFile(nameOf(container), userOf(container), path, mode);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(documentId, e);
        }
        try {
            StorageManager storage = getContext().getSystemService(StorageManager.class);
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.parseMode(mode),
                    new Proxy(file), mProxyHandler);
        } catch (IOException e) {
            try {
                file.close();
            } catch (IOException ignored) {
            }
            throw notFound(documentId, e);
        }
    }

    /* The other apps read and write the file of the service through this */
    private static final class Proxy extends ProxyFileDescriptorCallback {
        private final ParcelFileDescriptor mFile;

        Proxy(ParcelFileDescriptor file) {
            mFile = file;
        }

        @Override
        public long onGetSize() throws ErrnoException {
            return Os.fstat(mFile.getFileDescriptor()).st_size;
        }

        @Override
        public int onRead(long offset, int size, byte[] data) throws ErrnoException {
            try {
                return Os.pread(mFile.getFileDescriptor(), data, 0, size, offset);
            } catch (java.io.InterruptedIOException e) {
                throw new ErrnoException("pread", OsConstants.EINTR);
            }
        }

        @Override
        public int onWrite(long offset, int size, byte[] data) throws ErrnoException {
            try {
                return Os.pwrite(mFile.getFileDescriptor(), data, 0, size, offset);
            } catch (java.io.InterruptedIOException e) {
                throw new ErrnoException("pwrite", OsConstants.EINTR);
            }
        }

        @Override
        public void onFsync() throws ErrnoException {
            Os.fsync(mFile.getFileDescriptor());
        }

        @Override
        public void onRelease() {
            try {
                mFile.close();
            } catch (IOException e) {
                Log.w(TAG, "close", e);
            }
        }
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        String container = containerOf(parentDocumentId);
        String parent = pathOf(parentDocumentId);
        String base = displayName.replace('/', '_');
        boolean directory = Document.MIME_TYPE_DIR.equals(mimeType);
        ILinuxContainerService service = running(container);
        /* A name that exists gets a number, as Files expects */
        for (int i = 0; i < 100; i++) {
            String name = i == 0 ? base : numbered(base, i, directory);
            String path = ("/".equals(parent) ? "" : parent) + "/" + name;
            try {
                service.createFile(nameOf(container), userOf(container), path, directory);
                notifyChildren(parentDocumentId);
                return docId(container, path);
            } catch (android.os.ServiceSpecificException e) {
                if (e.getMessage() == null || !e.getMessage().contains("exists")) {
                    throw notFound(parentDocumentId, e);
                }
            } catch (Exception e) {
                throw notFound(parentDocumentId, e);
            }
        }
        throw new FileNotFoundException(displayName + " exists");
    }

    private static String numbered(String name, int n, boolean directory) {
        int dot = directory ? -1 : name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + n + ")" + name.substring(dot)
                : name + " (" + n + ")";
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        String container = containerOf(documentId);
        String path = pathOf(documentId);
        try {
            running(container).deleteFile(nameOf(container), userOf(container), path);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(documentId, e);
        }
        notifyChildren(docId(container, parentOf(path)));
    }

    @Override
    public String renameDocument(String documentId, String displayName)
            throws FileNotFoundException {
        String container = containerOf(documentId);
        String path = pathOf(documentId);
        String parent = parentOf(path);
        String to = ("/".equals(parent) ? "" : parent) + "/" + displayName.replace('/', '_');
        try {
            running(container).renameFile(nameOf(container), userOf(container), path, to);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw notFound(documentId, e);
        }
        notifyChildren(docId(container, parent));
        return docId(container, to);
    }

    private void notifyChildren(String parentDocumentId) {
        Uri uri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId);
        getContext().getContentResolver().notifyChange(uri, null);
    }
}
