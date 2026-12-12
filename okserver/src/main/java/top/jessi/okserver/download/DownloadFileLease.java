package top.jessi.okserver.download;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;

import top.jessi.okgo.utils.OkLogger;

final class DownloadFileLease implements AutoCloseable {
    // 未创建的文件还没有 inode。统一按大小写无关的路径互斥，以覆盖可移动存储。
    private static final Map<String, DownloadFileLease> ACTIVE = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    private final DownloadTask task;
    private final boolean deferOwnerDeletion;
    private File deleteOnClose;
    private String key;
    private String resolvedKey;

    DownloadFileLease(DownloadTask task) {
        this(task, false);
    }

    DownloadFileLease(DownloadTask task, boolean deferOwnerDeletion) {
        this.task = task;
        this.deferOwnerDeletion = deferOwnerDeletion;
    }

    void acquire(File target) throws IOException {
        synchronized (ACTIVE) {
            String path = pathKey(target);
            String resolved = target.getCanonicalPath();
            DownloadFileLease pathLease = ACTIVE.get(path);
            DownloadFileLease resolvedLease = ACTIVE.get(resolved);
            if ((pathLease != null && pathLease != this) || (resolvedLease != null && resolvedLease != this)) {
                throw new IOException("download target is already in use: " + target);
            }
            if (key != null) {
                if (pathLease == this || resolvedLease == this) return;
                throw new IOException("download lease already has a target: " + target);
            }
            key = path;
            resolvedKey = resolved;
            ACTIVE.put(key, this);
            ACTIVE.put(resolvedKey, this);
        }
    }

    static void deleteTarget(DownloadTask task, String path) {
        if (path == null) return;
        File file = new File(path);
        try {
            synchronized (ACTIVE) {
                DownloadFileLease pathLease = ACTIVE.get(pathKey(file));
                DownloadFileLease resolvedLease = ACTIVE.get(file.getCanonicalPath());
                if ((pathLease != null && pathLease.task != task) || (resolvedLease != null && resolvedLease.task != task)) {
                    OkLogger.w("cannot delete an active download target: " + path);
                } else if (pathLease != null && pathLease.deferOwnerDeletion) {
                    pathLease.deleteOnClose = file;
                } else if (resolvedLease != null && resolvedLease.deferOwnerDeletion) {
                    resolvedLease.deleteOnClose = file;
                } else {
                    deleteFile(file);
                }
            }
        } catch (IOException error) {
            OkLogger.w("cannot resolve download target: " + path);
        }
    }

    private static void deleteFile(File file) {
        try {
            if (file.isDirectory() || (!file.delete() && file.exists())) OkLogger.w("cannot delete download target: " + file);
        } catch (SecurityException error) {
            OkLogger.w("cannot delete download target: " + file);
        }
    }

    private static String pathKey(File file) throws IOException {
        File absolute = file.getAbsoluteFile();
        File parent = absolute.getParentFile();
        return parent == null ? absolute.getCanonicalPath() : new File(parent.getCanonicalFile(), absolute.getName()).getPath();
    }

    @Override
    public void close() {
        synchronized (ACTIVE) {
            if (key != null) {
                try {
                    if (deleteOnClose != null) deleteFile(deleteOnClose);
                } finally {
                    ACTIVE.remove(key);
                    ACTIVE.remove(resolvedKey);
                    key = null;
                    resolvedKey = null;
                }
            }
        }
    }
}
