/*
 * Copyright 2016 jeasonlzy(廖子尧)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package top.jessi.okserver.download;

import android.content.ContentValues;
import android.system.ErrnoException;
import android.system.Os;
import android.text.TextUtils;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.jessi.okgo.db.DownloadManager;
import top.jessi.okgo.exception.ChecksumException;
import top.jessi.okgo.exception.DownloadReadException;
import top.jessi.okgo.exception.HttpException;
import top.jessi.okgo.exception.OkGoException;
import top.jessi.okgo.exception.StorageException;
import top.jessi.okgo.model.ChecksumAlgorithm;
import top.jessi.okgo.model.HttpHeaders;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.utils.FileChecksum;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.IOUtils;
import top.jessi.okgo.utils.OkLogger;
import top.jessi.okserver.OkDownload;
import top.jessi.okserver.task.PriorityRunnable;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 文件的下载任务类
 */
public class DownloadTask implements Runnable {

    private static final int BUFFER_SIZE = 1024 * 8;
    private static final Pattern UNSATISFIED_RANGE = Pattern.compile("bytes \\*/([0-9]+)", Pattern.CASE_INSENSITIVE);

    public Progress progress;
    public Map<Object, DownloadListener> listeners;
    private ThreadPoolExecutor executor;
    private PriorityRunnable priorityRunnable;
    private PriorityRunnable verifiedRunnable;
    private VerifiedDownload requestedDownload;
    private VerifiedDownload runningDownload;
    private DownloadFileLease deliveryLease;
    private boolean deliveringFinish;
    private volatile long generation;
    private long checksumErrorDeliveryGeneration = -1;
    private boolean configurationNeedsSave;
    // 无效配置不能覆盖已有任务；该标记表示当前内存配置尚未写入数据库。
    private boolean invalidConfigurationNotPersisted;
    private boolean firstSave;
    private boolean legacyRunning;
    private DownloadRetry legacyRetry;
    private boolean removed;

    public DownloadTask(String tag, Request<File, ? extends Request> request) {
        HttpUtils.checkNotNull(tag, "tag == null");
        progress = new Progress();
        progress.tag = tag;
        progress.folder = OkDownload.getInstance().getFolder();
        progress.url = request.getBaseUrl();
        progress.status = Progress.NONE;
        progress.totalSize = -1;
        progress.request = request;
        firstSave = true;

        executor = OkDownload.getInstance().getThreadPool().getExecutor();
        listeners = Collections.synchronizedMap(new HashMap<>());
    }

    public DownloadTask(Progress progress) {
        HttpUtils.checkNotNull(progress, "progress == null");
        this.progress = progress;
        executor = OkDownload.getInstance().getThreadPool().getExecutor();
        listeners = Collections.synchronizedMap(new HashMap<>());
    }

    public synchronized DownloadTask folder(String folder) {
        if (folder != null && !TextUtils.isEmpty(folder.trim())) {
            if (!folder.equals(progress.folder)) {
                requireConfigurable();
                configurationNeedsSave = true;
            }
            progress.folder = folder;
        } else {
            OkLogger.w("folder is null, ignored!");
        }
        return this;
    }

    public synchronized DownloadTask fileName(String fileName) {
        if (fileName != null && !TextUtils.isEmpty(fileName.trim())) {
            if (!fileName.equals(progress.fileName)) {
                requireConfigurable();
                configurationNeedsSave = true;
            }
            progress.fileName = fileName;
        } else {
            OkLogger.w("fileName is null, ignored!");
        }
        return this;
    }

    public synchronized DownloadTask priority(int priority) {
        progress.priority = priority;
        return this;
    }

    public synchronized DownloadTask extra1(Serializable extra1) {
        progress.extra1 = extra1;
        return this;
    }

    public synchronized DownloadTask extra2(Serializable extra2) {
        progress.extra2 = extra2;
        return this;
    }

    public synchronized DownloadTask extra3(Serializable extra3) {
        progress.extra3 = extra3;
        return this;
    }

    /** 使用 MD5 校验下载文件，须在 save() 前设置；格式错误在启动后通过 onError 报告。 */
    public DownloadTask checksum(String expectedMd5) {
        return checksum(ChecksumAlgorithm.MD5, expectedMd5);
    }

    public synchronized DownloadTask checksum(ChecksumAlgorithm algorithm, String expectedChecksum) {
        // 空字符串表示显式配置了空算法，确保保存和恢复后仍进入校验下载流程。
        String algorithmName = algorithm == null ? "" : algorithm.name();
        if (!algorithmName.equals(progress.checksumAlgorithm) || !sameChecksum(expectedChecksum, progress.expectedChecksum)) {
            requireConfigurable();
            progress.checksumAlgorithm = algorithmName;
            progress.expectedChecksum = expectedChecksum;
            configurationNeedsSave = true;
        }
        return this;
    }

    private static boolean sameChecksum(String first, String second) {
        return first == null ? second == null : first.equalsIgnoreCase(second);
    }

    private boolean hasChecksum() {
        return progress.checksumAlgorithm != null || progress.expectedChecksum != null;
    }

    private IOException checksumConfigurationError() {
        if (!hasChecksum()) return null;
        try {
            ChecksumAlgorithm algorithm = TextUtils.isEmpty(progress.checksumAlgorithm)
                    ? null : ChecksumAlgorithm.valueOf(progress.checksumAlgorithm);
            new FileChecksum(algorithm, progress.expectedChecksum);
            return null;
        } catch (IllegalArgumentException error) {
            return new IOException(error.getMessage(), error);
        }
    }

    private void requireConfigurable() {
        if (removed || (legacyRunning && progress.status == Progress.LOADING)
                || priorityRunnable != null || requestedDownload != null) {
            throw new IllegalStateException("cannot change the configuration of an active or removed download task");
        }
    }

    /** 重新请求相同 tag 时更新请求；变更后须调用 save()。 */
    public synchronized void updateRequest(Request<File, ? extends Request> request) {
        if (request == null || TextUtils.isEmpty(request.getBaseUrl())) {
            throw new IllegalArgumentException("download request or URL is empty");
        }
        boolean sameUrl = Objects.equals(progress.url, request.getBaseUrl());
        if (sameUrl && progress.request != null && (priorityRunnable != null || requestedDownload != null
                || deliveryLease != null || deliveringFinish
                || (legacyRunning && progress.status == Progress.LOADING))) return;
        if (deliveryLease != null || deliveringFinish) {
            throw new IllegalStateException("cannot change the request while delivering a download result");
        }
        requireConfigurable();
        if (IOUtils.toByteArray(request) == null) {
            throw new IllegalArgumentException("download request cannot be persisted");
        }
        progress.request = request;
        progress.url = request.getBaseUrl();
        configurationNeedsSave = true;
    }

    /**
     * 为已保存的摘要下载任务更换请求并保留断点。调用方须确保新请求指向同一预期文件。
     * 返回前持久化新请求；下载完成后仍会校验已配置的摘要。
     */
    public synchronized DownloadTask refreshRequest(Request<File, ? extends Request> request) {
        requireSaved();
        requireConfigurable();
        if (invalidConfigurationNotPersisted) {
            throw new IllegalStateException("cannot refresh a request with an invalid checksum configuration");
        }
        if (request == null || TextUtils.isEmpty(request.getBaseUrl())) {
            throw new IllegalArgumentException("download request or URL is empty");
        }
        if (IOUtils.toByteArray(request) == null) {
            throw new IllegalArgumentException("download request cannot be persisted");
        }
        if (progress.checksumAlgorithm == null || progress.expectedChecksum == null) {
            throw new IllegalStateException("refreshing a download request requires a checksum");
        }
        Request<?, ? extends Request> previousRequest = progress.request;
        String previousUrl = progress.url;
        progress.request = request;
        progress.url = request.getBaseUrl();
        try {
            if (!DownloadManager.getInstance().saveDownload(progress)) {
                throw new IllegalStateException("cannot save refreshed download request: " + progress.tag);
            }
        } catch (RuntimeException error) {
            progress.request = previousRequest;
            progress.url = previousUrl;
            throw error;
        }
        return this;
    }

    public synchronized DownloadTask save() {
        requireOwner();
        DownloadManager manager = DownloadManager.getInstance();
        IOException checksumError = checksumConfigurationError();
        if (checksumError != null && manager.get(progress.tag) != null) {
            requireConfigurable();
            // 保留已有持久化配置和断点；当前无效配置只用于本次失败回调。
            generation++;
            firstSave = false;
            configurationNeedsSave = false;
            invalidConfigurationNotPersisted = true;
            return this;
        }
        String path = !TextUtils.isEmpty(progress.folder) && !TextUtils.isEmpty(progress.fileName)
                ? new File(progress.folder, progress.fileName).getAbsolutePath() : null;
        boolean reconfigure = configurationNeedsSave || (path != null && !Objects.equals(path, progress.filePath));
        Progress previous = firstSave || reconfigure ? manager.get(progress.tag) : null;
        if (reconfigure && !firstSave && !hasChecksum() && previous != null
                && previous.checksumAlgorithm == null && previous.expectedChecksum == null
                && Objects.equals(progress.url, previous.url)
                && Objects.equals(progress.folder, previous.folder)
                && Objects.equals(progress.fileName, previous.fileName)
                && Objects.equals(path, previous.filePath)) {
            // 配置改回已保存的目标时保留当前普通下载的断点和状态。
            reconfigure = false;
        }
        Throwable previousError = progress.exception;
        if (reconfigure) {
            requireConfigurable();
            configurationNeedsSave = true;
            clearVerifiedCheckpoint();
            progress.filePath = path;
            progress.forceDownload = false;
            progress.status = Progress.NONE;
            progress.exception = null;
            generation++;
            // URL 可以是会过期的签名地址；同一目标和摘要仍可复用断点，完成后校验整个文件。
            // 没有摘要时无法确认新旧 URL 的文件一致，不恢复旧断点。
            if (hasChecksum() && previous != null && path != null && path.equals(previous.filePath)
                    && Objects.equals(progress.checksumAlgorithm, previous.checksumAlgorithm)
                    && sameChecksum(progress.expectedChecksum, previous.expectedChecksum)) {
                restoreCheckpoint(previous);
            }
        } else if (path != null) {
            progress.filePath = path;
        }
        if (!manager.saveDownload(progress)) {
            if (reconfigure && previous != null) {
                restoreCheckpoint(previous);
                progress.filePath = previous.filePath;
                progress.status = previous.status;
                progress.exception = previousError;
            }
            throw new IllegalStateException("cannot save download task: " + progress.tag);
        }
        firstSave = false;
        configurationNeedsSave = false;
        invalidConfigurationNotPersisted = false;
        if (previous != null && !Objects.equals(previous.downloadPartPath, progress.downloadPartPath)) {
            File obsolete = getOwnedPart(previous);
            if (obsolete != null) {
                try {
                    // 新目标可能正好是旧断点的另一个拼写或符号链接。
                    if (path == null || !obsolete.getCanonicalPath().equalsIgnoreCase(new File(path).getCanonicalPath())) {
                        DownloadFileLease.deleteTarget(this, obsolete.getPath());
                    }
                } catch (IOException | SecurityException error) {
                    OkLogger.w("cannot clean up obsolete download part: " + obsolete);
                }
            }
        }
        return this;
    }

    private void restoreCheckpoint(Progress saved) {
        progress.downloadPartPath = saved.downloadPartPath;
        progress.downloadETag = saved.downloadETag;
        progress.forceDownload = saved.forceDownload;
        progress.currentSize = saved.currentSize;
        progress.totalSize = saved.totalSize;
        progress.fraction = saved.fraction;
    }

    public DownloadTask register(DownloadListener listener) {
        if (listener != null) {
            listeners.put(listener.tag, listener);
        }
        return this;
    }

    public void unRegister(DownloadListener listener) {
        HttpUtils.checkNotNull(listener, "listener == null");
        listeners.remove(listener.tag);
    }

    public void unRegister(String tag) {
        HttpUtils.checkNotNull(tag, "tag == null");
        listeners.remove(tag);
    }

    private void requireOwner() {
        if (removed || !isRegistered()) {
            throw new IllegalStateException("download task is no longer registered: " + progress.tag);
        }
    }

    private boolean isRegistered() {
        return OkDownload.getInstance().getTask(progress.tag) == this;
    }

    private void requireSaved() {
        requireOwner();
        if (firstSave || configurationNeedsSave || DownloadManager.getInstance().get(progress.tag) == null) {
            throw new IllegalStateException("you must call DownloadTask#save() before DownloadTask#start()！");
        }
    }

    public synchronized void start() {
        requireSaved();
        IOException checksumError = checksumConfigurationError();
        if (checksumError != null) {
            reportChecksumConfigurationError(checksumError);
            return;
        }
        if (hasChecksum()) {
            // 完成交付尚未结束时，重复 start 属于当前尝试，不能使其成功回调失效。
            if (requestedDownload == null && !deliveringFinish) enqueueVerified();
            return;
        }
        if (progress.status == Progress.NONE || progress.status == Progress.PAUSE || progress.status == Progress.ERROR) {
            long attempt = ++generation;
            postOnStart(progress);
            postWaiting(progress);
            priorityRunnable = new PriorityRunnable(progress.priority, () -> runLegacyTask(attempt));
            if (!legacyRunning) dispatchLegacy();
        } else if (progress.status == Progress.FINISH) {
            if (progress.filePath == null) {
                postOnError(progress, new StorageException("the file of the task with tag:" + progress.tag + " may be invalid or damaged, please call the method restart() to download again！"));
            } else {
                File file = new File(progress.filePath);
                if (file.exists() && file.length() == progress.totalSize) {
                    postOnFinish(progress, new File(progress.filePath));
                } else {
                    postOnError(progress, new StorageException("the file " + progress.filePath + " may be invalid or damaged, please call the method restart() to download again！"));
                }
            }
        } else {
            OkLogger.w("the task with tag " + progress.tag + " is already in the download queue, current task status is " + progress.status);
        }
    }

    public synchronized void restart() {
        requireSaved();
        IOException checksumError = checksumConfigurationError();
        if (checksumError != null) {
            reportChecksumConfigurationError(checksumError);
            return;
        }
        if (hasChecksum()) {
            cancelVerified();
            resetVerifiedPart();
            progress.forceDownload = true;
            enqueueVerified();
            return;
        }
        pause();
        DownloadFileLease.deleteTarget(this, progress.filePath);
        progress.status = Progress.NONE;
        progress.currentSize = 0;
        progress.totalSize = -1;
        progress.fraction = 0;
        progress.speed = 0;
        DownloadManager.getInstance().replace(progress);
        start();
    }

    private void reportChecksumConfigurationError(IOException error) {
        if (checksumErrorDeliveryGeneration == generation) return;
        generation++;
        final long attempt = generation;
        checksumErrorDeliveryGeneration = attempt;
        progress.status = Progress.ERROR;
        progress.speed = 0;
        progress.exception = error;
        if (!invalidConfigurationNotPersisted) {
            try {
                if (!persistVerified()) OkLogger.w("cannot persist failed download task: " + progress.tag);
            } catch (RuntimeException persistenceError) {
                OkLogger.w("cannot persist failed download task: " + progress.tag);
                OkLogger.printStackTrace(persistenceError);
            }
        }
        HttpUtils.runOnUiThread(() -> {
            try {
                notifyListeners(attempt, listener -> listener.onStart(progress));
                notifyListeners(attempt, listener -> {
                    if (progress.status == Progress.ERROR) listener.onProgress(progress);
                });
                notifyListeners(attempt, listener -> listener.onError(progress));
            } finally {
                synchronized (DownloadTask.this) {
                    if (checksumErrorDeliveryGeneration == attempt) checksumErrorDeliveryGeneration = -1;
                }
            }
        });
    }

    /** 暂停的方法 */
    public synchronized void pause() {
        if (removed || !isRegistered()) return;
        if (hasChecksum()) {
            if (requestedDownload != null) {
                cancelVerified();
                progress.speed = 0;
                progress.status = Progress.PAUSE;
                persistVerified();
                postVerifiedProgress(Progress.PAUSE);
            }
            return;
        }
        if (progress.status == Progress.WAITING || progress.status == Progress.LOADING) {
            generation++;
            if (legacyRetry != null) legacyRetry.cancel();
            if (priorityRunnable != null) executor.remove(priorityRunnable);
            priorityRunnable = null;
            postPause(progress);
        } else {
            OkLogger.w("only the task with status WAITING(1) or LOADING(2) can pause, current status is " + progress.status);
        }
    }

    /** 删除一个任务,会删除下载文件 */
    public void remove() {
        remove(false);
    }

    /** 删除一个任务,会删除下载文件 */
    public synchronized DownloadTask remove(boolean isDeleteFile) {
        OkDownload manager = OkDownload.getInstance();
        if (removed || manager.getTask(progress.tag) != this) return null;
        pause();
        generation++;
        removed = true;
        if (hasChecksum()) resetVerifiedPart();
        if (isDeleteFile) DownloadFileLease.deleteTarget(this, progress.filePath);
        DownloadManager.getInstance().delete(progress.tag);
        DownloadTask task = manager.removeTask(progress.tag);
        HttpUtils.runOnUiThread(() -> {
            try {
                for (DownloadListener listener : snapshotListeners()) listener.onRemove(progress);
            } finally {
                listeners.clear();
            }
        });
        return task;
    }

    @Override
    public void run() {
        long attempt;
        synchronized (this) {
            if (hasChecksum() || legacyRunning || priorityRunnable != null || removed || !isRegistered()) return;
            attempt = generation;
        }
        runLegacyTask(attempt);
    }

    private void dispatchLegacy() {
        try {
            executor.execute(priorityRunnable);
        } catch (RejectedExecutionException error) {
            priorityRunnable = null;
            postOnError(progress, error);
        }
    }

    private void runLegacyTask(long attempt) {
        long offset;
        synchronized (this) {
            if (generation != attempt || legacyRunning || removed || !isRegistered() || hasChecksum()) return;
            legacyRunning = true;
            priorityRunnable = null;
            progress.status = Progress.LOADING;
            offset = progress.currentSize;
        }
        try (DownloadFileLease lease = new DownloadFileLease(this)) {
            if (offset < 0) throw OkGoException.BREAKPOINT_EXPIRED();
            if (offset > 0 && progress.filePath != null && !new File(progress.filePath).exists()) {
                throw OkGoException.BREAKPOINT_NOT_EXIST();
            }
            Request<?, ? extends Request> request = progress.request;
            request.headers(HttpHeaders.HEAD_KEY_RANGE, "bytes=" + offset + "-");
            request.headers(HttpHeaders.HEAD_KEY_ACCEPT_ENCODING, "identity");
            DownloadRetry retry = new DownloadRetry(request, request.getRawCall());
            synchronized (this) {
                if (generation != attempt) {
                    retry.cancel();
                    retry.close();
                    return;
                }
                legacyRetry = retry;
            }
            try (DownloadRetry ignored = retry) {
                while (true) {
                    Response response = retry.execute();
                    try (ResponseBody body = response.body()) {
                        RandomAccessFile output;
                        File target;
                        long responseEnd;
                        synchronized (this) {
                            if (generation != attempt) return;
                            if (response.code() == 416 && offset > 0 && offset == progress.totalSize
                                    && !TextUtils.isEmpty(progress.filePath)
                                    && matchesUnsatisfiedRange(response.header("Content-Range"), offset)) {
                                target = new File(progress.filePath);
                                lease.acquire(target);
                                if (!target.isFile() || target.length() != offset) throw OkGoException.BREAKPOINT_EXPIRED();
                                postOnFinish(progress, target);
                                return;
                            }
                            if (body == null) throw new HttpException("response body is null");
                            String encoding = response.header(HttpHeaders.HEAD_KEY_CONTENT_ENCODING);
                            if (encoding != null && !"identity".equalsIgnoreCase(encoding)) {
                                throw new IOException("unsupported download content encoding: " + encoding);
                            }
                            if (response.code() == 206) {
                                VerifiedDownload.Range range = VerifiedDownload.parseRange(
                                        response.header("Content-Range"), offset, body.contentLength(), progress.totalSize);
                                // 普通下载一次只处理完整的剩余区间，避免把短分段当作完整文件。
                                if (range.endExclusive != range.totalSize) {
                                    throw new IOException("incomplete download range");
                                }
                                progress.totalSize = range.totalSize;
                                responseEnd = range.endExclusive;
                            } else if (response.code() == 200) {
                                // 服务端忽略 Range 时，完整响应必须从头写入。
                                offset = 0;
                                progress.currentSize = 0;
                                progress.fraction = 0;
                                progress.totalSize = body.contentLength();
                                responseEnd = progress.totalSize;
                            } else {
                                throw new HttpException("download failed: HTTP " + response.code());
                            }
                            target = resolveLegacyTarget(response, body);
                            output = openLegacyOutput(lease, offset, target);
                        }
                        if (output == null) return;
                        try (RandomAccessFile destination = output;
                             InputStream input = new BufferedInputStream(body.byteStream(), BUFFER_SIZE)) {
                            byte[] buffer = new byte[BUFFER_SIZE];
                            while (generation == attempt) {
                                int length;
                                try {
                                    length = input.read(buffer);
                                } catch (IOException error) {
                                    throw DownloadReadException.mark(error);
                                }
                                synchronized (this) {
                                    if (generation != attempt) return;
                                    if (length == -1) break;
                                    if (responseEnd >= 0 && length > responseEnd - progress.currentSize) {
                                        throw new IOException("download exceeded response length");
                                    }
                                    destination.write(buffer, 0, length);
                                    Progress.changeProgress(progress, length, this::postLoading);
                                }
                            }
                        }
                        synchronized (this) {
                            if (generation != attempt) return;
                            if (responseEnd >= 0 && progress.currentSize != responseEnd) {
                                throw DownloadReadException.mark(new EOFException("download response ended early"));
                            }
                            if (responseEnd < 0) progress.totalSize = progress.currentSize;
                            if (target.length() != progress.totalSize) throw OkGoException.BREAKPOINT_EXPIRED();
                            postOnFinish(progress, target);
                        }
                        return;
                    } catch (IOException error) {
                        if (!DownloadReadException.isReadFailure(error) || !retry.retryRead()) throw error;
                        synchronized (this) {
                            if (generation != attempt) return;
                            progress.currentSize = offset;
                            progress.fraction = progress.totalSize > 0 ? offset * 1.0f / progress.totalSize : 0;
                            updateDatabase(progress);
                        }
                    }
                }
            }
        } catch (Exception error) {
            synchronized (this) {
                if (generation == attempt) postOnError(progress, error);
            }
        } finally {
            synchronized (this) {
                legacyRunning = false;
                legacyRetry = null;
                if (priorityRunnable != null) dispatchLegacy();
                dispatchVerified();
            }
        }
    }

    private static boolean matchesUnsatisfiedRange(String header, long expectedSize) {
        Matcher matcher = UNSATISFIED_RANGE.matcher(header == null ? "" : header.trim());
        if (!matcher.matches()) return false;
        try {
            return Long.parseLong(matcher.group(1)) == expectedSize;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private File resolveLegacyTarget(Response response, ResponseBody body) throws StorageException {
        int code = response.code();
        if (code == 404 || code >= 500) throw HttpException.NET_ERROR();
        if (body == null) throw new HttpException("response body is null");
        if (progress.totalSize == -1) progress.totalSize = body.contentLength();
        if (TextUtils.isEmpty(progress.fileName)) progress.fileName = HttpUtils.getNetFileName(response, progress.url);
        if (!IOUtils.createFolder(progress.folder)) throw StorageException.NOT_AVAILABLE();
        if (TextUtils.isEmpty(progress.filePath)) {
            progress.filePath = new File(progress.folder, progress.fileName).getAbsolutePath();
        }
        return new File(progress.filePath);
    }

    private RandomAccessFile openLegacyOutput(DownloadFileLease lease, long offset, File target)
            throws IOException, OkGoException, StorageException {
        lease.acquire(target);
        if ((offset > 0 && (!target.isFile() || target.length() < offset))
                || (progress.totalSize >= 0 && offset > progress.totalSize)) throw OkGoException.BREAKPOINT_EXPIRED();
        if (target.isDirectory()) throw new StorageException("download target is a directory: " + target);
        if (offset == 0 && target.exists() && !target.delete()) throw new IOException("cannot replace download target: " + target);
        if (offset > 0 && offset == progress.totalSize) {
            if (offset != target.length()) throw OkGoException.BREAKPOINT_EXPIRED();
            postOnFinish(progress, target);
            return null;
        }
        RandomAccessFile output = new RandomAccessFile(target, "rw");
        try {
            if (offset > 0) {
                if (output.length() < offset) throw OkGoException.BREAKPOINT_EXPIRED();
                // 进程退出时，文件可能比最后一次持久化的偏移多写入了一部分。
                output.setLength(offset);
            }
            output.seek(offset);
            progress.currentSize = offset;
            DownloadManager.getInstance().replace(progress);
            return output;
        } catch (IOException | OkGoException | RuntimeException error) {
            IOUtils.closeQuietly(output);
            throw error;
        }
    }

    private void enqueueVerified() {
        generation++;
        requestedDownload = new VerifiedDownload(this);
        progress.status = Progress.WAITING;
        progress.speed = 0;
        progress.exception = null;
        if (!persistVerified()) {
            failVerified(requestedDownload, new IOException("cannot persist download task: " + progress.tag));
            return;
        }
        postCallback(listener -> listener.onStart(progress));
        postVerifiedProgress(Progress.WAITING);
        dispatchVerified();
    }

    private void dispatchVerified() {
        if (requestedDownload == null || legacyRunning || runningDownload != null || verifiedRunnable != null || deliveryLease != null) return;
        VerifiedDownload download = requestedDownload;
        verifiedRunnable = new PriorityRunnable(progress.priority, () -> runVerified(download));
        try {
            executor.execute(verifiedRunnable);
        } catch (RejectedExecutionException error) {
            verifiedRunnable = null;
            failVerified(download, error);
        }
    }

    private void cancelVerified() {
        generation++;
        if (requestedDownload != null) requestedDownload.cancel();
        requestedDownload = null;
        if (verifiedRunnable != null) executor.remove(verifiedRunnable);
        verifiedRunnable = null;
        if (deliveryLease != null && !deliveringFinish) {
            deliveryLease.close();
            deliveryLease = null;
        }
    }

    private void runVerified(VerifiedDownload download) {
        long attempt;
        synchronized (this) {
            if (requestedDownload != download) return;
            verifiedRunnable = null;
            runningDownload = download;
            attempt = generation;
            progress.status = Progress.LOADING;
            persistVerified();
        }
        File result = null;
        Throwable failure = null;
        DownloadFileLease lease = new DownloadFileLease(this, true);
        try {
            result = download.execute(lease);
        } catch (IOException | RuntimeException error) {
            failure = error;
        } finally {
            synchronized (this) {
                runningDownload = null;
                if (result != null && attempt == generation) {
                    postVerifiedFinish(result, lease);
                } else {
                    lease.close();
                    if (failure != null) failVerified(download, failure);
                }
                dispatchVerified();
            }
        }
    }

    private void requireActive(VerifiedDownload download) throws IOException {
        if (requestedDownload != download) throw new InterruptedIOException("download canceled");
    }

    synchronized void setVerifiedTarget(VerifiedDownload download, File target, String fileName) throws IOException {
        requireActive(download);
        progress.filePath = target.getAbsolutePath();
        progress.fileName = fileName;
        requireVerifiedPersistence();
    }

    synchronized File getVerifiedPart(VerifiedDownload download, File target) throws IOException {
        requireActive(download);
        File part = getOwnedPart(progress);
        if (part != null && part.getCanonicalFile().equals(new File(target.getParentFile().getCanonicalFile(), part.getName()))
                && part.isFile() && progress.currentSize > 0 && part.length() >= progress.currentSize
                && (progress.totalSize < 0 || progress.currentSize <= progress.totalSize)) {
            return part;
        }
        if (progress.downloadPartPath != null || progress.currentSize != 0 || progress.totalSize != -1) {
            resetVerifiedPart();
            requireVerifiedPersistence();
        }
        return null;
    }

    synchronized RandomAccessFile openVerifiedPart(VerifiedDownload download, File target, File part,
                                                   long offset, long total, String etag) throws IOException {
        requireActive(download);
        if (offset == 0) {
            resetVerifiedPart();
            File parent = target.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())) {
                throw new IOException("cannot create download directory: " + parent);
            }
            part = File.createTempFile(VerifiedDownload.PART_PREFIX, VerifiedDownload.PART_SUFFIX, parent);
            if (part.equals(target)) {
                deletePart(part);
                throw new IOException("temporary file conflicts with download target: " + target);
            }
            progress.downloadPartPath = part.getAbsolutePath();
        }
        if (part == null || !part.isFile() || part.length() < offset) throw new IOException("download part is missing or truncated");
        progress.currentSize = offset;
        progress.totalSize = total;
        progress.downloadETag = etag;
        requireVerifiedPersistence();
        RandomAccessFile output = new RandomAccessFile(part, "rw");
        try {
            if (output.length() < offset) throw new IOException("download part was truncated");
            output.setLength(offset);
            output.seek(offset);
            return output;
        } catch (IOException | RuntimeException error) {
            IOUtils.closeQuietly(output);
            throw error;
        }
    }

    synchronized File currentVerifiedPart(VerifiedDownload download) throws IOException {
        requireActive(download);
        return new File(progress.downloadPartPath);
    }

    synchronized void updateVerifiedBytes(VerifiedDownload download, int length) throws IOException {
        requireActive(download);
        Progress.changeProgress(progress, length, updated -> {
            if (updated.totalSize < 0) updated.fraction = 0;
            persistVerified();
            postVerifiedProgress(Progress.LOADING);
        });
    }

    synchronized void rewindVerifiedBytes(VerifiedDownload download, long offset) throws IOException {
        requireActive(download);
        progress.currentSize = offset;
        progress.fraction = progress.totalSize > 0 ? offset * 1.0f / progress.totalSize : 0;
        progress.speed = 0;
        requireVerifiedPersistence();
    }

    synchronized void finishVerified(VerifiedDownload download, File target, File part, long length) throws IOException {
        requireActive(download);
        if (part != null) {
            // 先持久化完整断点，保证进程在文件替换前后退出时都能重新校验并恢复。
            boolean wasForced = progress.forceDownload;
            progress.currentSize = length;
            progress.totalSize = length;
            progress.fraction = 1.0f;
            progress.forceDownload = false;
            try {
                requireVerifiedPersistence();
            } catch (IOException | RuntimeException error) {
                progress.forceDownload = wasForced;
                throw error;
            }
            try {
                Os.rename(part.getAbsolutePath(), target.getAbsolutePath());
            } catch (ErrnoException error) {
                progress.forceDownload = wasForced;
                throw new IOException("cannot replace download target: " + target, error);
            }
            progress.downloadPartPath = null;
        } else {
            // 在完成状态保存成功前保留原断点，避免数据库失败时留下无法恢复的孤儿文件。
            File oldPart = getOwnedPart(progress);
            String oldPartPath = progress.downloadPartPath;
            String oldETag = progress.downloadETag;
            boolean wasForced = progress.forceDownload;
            long oldSize = progress.currentSize;
            long oldTotal = progress.totalSize;
            float oldFraction = progress.fraction;
            progress.downloadPartPath = null;
            progress.downloadETag = null;
            progress.forceDownload = false;
            progress.currentSize = length;
            progress.totalSize = length;
            progress.fraction = 1.0f;
            progress.speed = 0;
            progress.status = Progress.FINISH;
            try {
                requireVerifiedPersistence();
            } catch (IOException | RuntimeException error) {
                progress.downloadPartPath = oldPartPath;
                progress.downloadETag = oldETag;
                progress.forceDownload = wasForced;
                progress.currentSize = oldSize;
                progress.totalSize = oldTotal;
                progress.fraction = oldFraction;
                throw error;
            }
            if (oldPart != null) {
                try {
                    deletePart(oldPart);
                } catch (SecurityException error) {
                    OkLogger.w("cannot delete download part: " + oldPart);
                }
            }
            return;
        }
        progress.downloadETag = null;
        progress.forceDownload = false;
        progress.currentSize = length;
        progress.totalSize = length;
        progress.fraction = 1.0f;
        progress.speed = 0;
        progress.status = Progress.FINISH;
        // 重命名已提交文件，不应再将后续数据库错误当作文件提交失败。
        // 上面的完整断点可在下次恢复时通过校验目标文件修复状态。
        try {
            if (!persistVerified()) OkLogger.w("cannot persist completed download task: " + progress.tag);
        } catch (RuntimeException error) {
            OkLogger.w("cannot persist completed download task: " + progress.tag);
            OkLogger.printStackTrace(error);
        }
    }

    private synchronized void failVerified(VerifiedDownload download, Throwable error) {
        if (requestedDownload != download) return;
        if (error instanceof ChecksumException || error instanceof VerifiedDownload.BadRangeException) resetVerifiedPart();
        requestedDownload = null;
        progress.status = Progress.ERROR;
        progress.speed = 0;
        progress.exception = error;
        persistVerified();
        postVerifiedProgress(Progress.ERROR);
        postCallback(listener -> listener.onError(progress));
    }

    private void postVerifiedFinish(File target, DownloadFileLease lease) {
        deliveryLease = lease;
        long attempt = generation;
        HttpUtils.runOnUiThread(() -> {
            try {
                synchronized (DownloadTask.this) {
                    if (deliveryLease != lease || attempt != generation || !isRegistered()) return;
                    deliveringFinish = true;
                    requestedDownload = null;
                }
                notifyListeners(attempt, listener -> listener.onProgress(progress));
                notifyListeners(attempt, listener -> listener.onFinish(target, progress));
            } finally {
                synchronized (DownloadTask.this) {
                    lease.close();
                    if (deliveryLease == lease) {
                        deliveryLease = null;
                        deliveringFinish = false;
                        dispatchVerified();
                    }
                }
            }
        });
    }

    private void postVerifiedProgress(int status) {
        postCallback(listener -> {
            if (progress.status == status) listener.onProgress(progress);
        });
    }

    private static File getOwnedPart(Progress progress) {
        if (progress.downloadPartPath == null || progress.filePath == null) return null;
        File part = new File(progress.downloadPartPath);
        File target = new File(progress.filePath);
        if (!Objects.equals(part.getParent(), target.getParent()) || part.equals(target)
                || !part.getName().startsWith(VerifiedDownload.PART_PREFIX) || !part.getName().endsWith(VerifiedDownload.PART_SUFFIX)) return null;
        return part;
    }

    private void resetVerifiedPart() {
        File part = getOwnedPart(progress);
        if (part != null) deletePart(part);
        clearVerifiedCheckpoint();
    }

    private void clearVerifiedCheckpoint() {
        progress.downloadPartPath = null;
        progress.downloadETag = null;
        progress.currentSize = 0;
        progress.totalSize = -1;
        progress.fraction = 0;
    }

    private static void deletePart(File part) {
        if (!part.delete() && part.exists()) OkLogger.w("cannot delete download part: " + part);
    }

    private boolean persistVerified() {
        return DownloadManager.getInstance().updateVerifiedDownload(progress);
    }

    private void requireVerifiedPersistence() throws IOException {
        if (!persistVerified()) throw new IOException("cannot persist download task: " + progress.tag);
    }

    private interface ListenerCallback {
        void call(DownloadListener listener);
    }

    private void postCallback(ListenerCallback callback) {
        long attempt = generation;
        HttpUtils.runOnUiThread(() -> notifyListeners(attempt, callback));
    }

    private void notifyListeners(long attempt, ListenerCallback callback) {
        for (DownloadListener listener : snapshotListeners()) {
            if (attempt != generation || !isRegistered()) break;
            callback.call(listener);
        }
    }

    private List<DownloadListener> snapshotListeners() {
        Map<Object, DownloadListener> current = listeners;
        synchronized (current) {
            return new ArrayList<>(current.values());
        }
    }

    private void postOnStart(Progress current) {
        current.speed = 0;
        current.status = Progress.NONE;
        updateDatabase(current);
        postCallback(listener -> listener.onStart(current));
    }

    private void postWaiting(Progress current) {
        current.speed = 0;
        current.status = Progress.WAITING;
        updateDatabase(current);
        postCallback(listener -> listener.onProgress(current));
    }

    private void postPause(Progress current) {
        current.speed = 0;
        current.status = Progress.PAUSE;
        updateDatabase(current);
        postCallback(listener -> listener.onProgress(current));
    }

    private void postLoading(Progress current) {
        updateDatabase(current);
        postCallback(listener -> listener.onProgress(current));
    }

    private void postOnError(Progress current, Throwable error) {
        current.speed = 0;
        current.status = Progress.ERROR;
        current.exception = error;
        updateDatabase(current);
        postCallback(listener -> listener.onProgress(current));
        postCallback(listener -> listener.onError(current));
    }

    private void postOnFinish(Progress current, File target) {
        current.speed = 0;
        current.fraction = 1.0f;
        current.status = Progress.FINISH;
        updateDatabase(current);
        postCallback(listener -> listener.onProgress(current));
        postCallback(listener -> listener.onFinish(target, current));
    }

    private void updateDatabase(Progress progress) {
        ContentValues contentValues = Progress.buildUpdateContentValues(progress);
        DownloadManager.getInstance().update(contentValues, progress.tag);
    }
}
