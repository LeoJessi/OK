package top.jessi.okserver.download;

import android.text.TextUtils;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Response;
import okhttp3.ResponseBody;
import top.jessi.okgo.exception.ChecksumException;
import top.jessi.okgo.exception.DownloadReadException;
import top.jessi.okgo.model.ChecksumAlgorithm;
import top.jessi.okgo.model.HttpHeaders;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.utils.FileChecksum;
import top.jessi.okgo.utils.HttpUtils;

final class VerifiedDownload {
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
    static final String PART_PREFIX = "okserver-download-";
    static final String PART_SUFFIX = ".part";

    private final DownloadTask task;
    private final String algorithm;
    private final String expectedChecksum;
    private final String filePath;
    private final String folder;
    private final String url;
    private final Request<?, ? extends Request> request;
    private final boolean forceDownload;
    private final long savedSize;
    private final long savedTotal;
    private final String savedETag;
    private volatile boolean canceled;
    private volatile DownloadRetry retry;

    VerifiedDownload(DownloadTask task) {
        this.task = task;
        // 入队时持有任务锁。暂停返回后，调用方可以立即配置下一次下载。
        Progress progress = task.progress;
        algorithm = progress.checksumAlgorithm;
        expectedChecksum = progress.expectedChecksum;
        filePath = progress.filePath;
        folder = progress.folder;
        url = progress.url;
        request = progress.request;
        forceDownload = progress.forceDownload;
        savedSize = progress.currentSize;
        savedTotal = progress.totalSize;
        savedETag = progress.downloadETag;
    }

    void cancel() {
        canceled = true;
        DownloadRetry active = retry;
        if (active != null) active.cancel();
    }

    void checkCanceled() throws InterruptedIOException {
        if (canceled) throw new InterruptedIOException("download canceled");
    }

    File execute(DownloadFileLease lease) throws IOException {
        checkCanceled();
        FileChecksum checksum;
        try {
            ChecksumAlgorithm parsedAlgorithm = TextUtils.isEmpty(algorithm) ? null : ChecksumAlgorithm.valueOf(algorithm);
            checksum = new FileChecksum(parsedAlgorithm, expectedChecksum);
        } catch (IllegalArgumentException error) {
            throw new IOException(error.getMessage(), error);
        }
        try {
            File target = TextUtils.isEmpty(filePath) ? null : new File(filePath);
            File part = null;
            long offset = 0;
            long totalSize = -1;
            String previousETag = null;
            if (target != null) {
                lease.acquire(target);
                if (reuseTarget(checksum, target)) return target;
                part = task.getVerifiedPart(this, target);
                if (part != null) {
                    offset = savedSize;
                    totalSize = savedTotal;
                    previousETag = savedETag;
                }
                if (offset > 0 && offset == totalSize && part.length() == offset) {
                    verifyAndFinish(checksum, target, part, offset);
                    return target;
                }
            }

            while (true) {
                DownloadRetry currentRetry = newRetry(checksum, offset, previousETag);
                retry = currentRetry;
                if (canceled) currentRetry.cancel();
                try (DownloadRetry ignored = currentRetry) {
                    while (true) {
                        Response response = currentRetry.execute();
                        try (ResponseBody body = response.body()) {
                            checkCanceled();
                            int code = response.code();
                            if (code == 416 && offset > 0) throw new BadRangeException("download range is no longer satisfiable");
                            if (code != 200 && code != 206) throw new IOException("download failed: HTTP " + code);
                            if (body == null) throw new IOException("download response body is null");
                            String encoding = response.header(HttpHeaders.HEAD_KEY_CONTENT_ENCODING);
                            if (encoding != null && !"identity".equalsIgnoreCase(encoding)) throw new IOException("unsupported download content encoding: " + encoding);

                            if (target == null) {
                                String name = HttpUtils.getNetFileName(response, url);
                                if (name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0 || ".".equals(name) || "..".equals(name)) {
                                    throw new IOException("invalid download file name: " + name);
                                }
                                target = new File(folder, name).getAbsoluteFile();
                                lease.acquire(target);
                                task.setVerifiedTarget(this, target, name);
                                if (reuseTarget(checksum, target)) return target;
                            }

                            String responseETag = response.header(HttpHeaders.HEAD_KEY_E_TAG);
                            String etag = strongETag(responseETag);
                            long responseEnd;
                            if (code == 206) {
                                Range range = parseRange(response.header("Content-Range"), offset, body.contentLength(), totalSize);
                                if (offset > 0 && previousETag != null && responseETag != null && !previousETag.equals(responseETag)) {
                                    throw new BadRangeException("download representation changed");
                                }
                                if (offset > 0 && previousETag != null) etag = previousETag;
                                totalSize = range.totalSize;
                                responseEnd = range.endExclusive;
                            } else {
                                offset = 0;
                                totalSize = body.contentLength();
                                responseEnd = totalSize;
                            }

                            try (RandomAccessFile output = task.openVerifiedPart(this, target, part, offset, totalSize, etag)) {
                                part = task.currentVerifiedPart(this);
                                offset = transfer(body.byteStream(), output, offset, responseEnd);
                            }
                            previousETag = etag;
                            break;
                        } catch (IOException error) {
                            if (!DownloadReadException.isReadFailure(error) || !currentRetry.retryRead()) throw error;
                            task.rewindVerifiedBytes(this, offset);
                        }
                    }
                } finally {
                    retry = null;
                }
                if (offset < totalSize) continue;
                break;
            }
            verifyAndFinish(checksum, target, part, offset);
            return target;
        } finally {
            retry = null;
        }
    }

    private boolean reuseTarget(FileChecksum checksum, File target) throws IOException {
        if (forceDownload) return false;
        long length;
        try {
            length = checksum.verifyStable(target, () -> canceled);
        } catch (ChecksumException mismatch) {
            return false;
        }
        if (length < 0) return false;
        task.finishVerified(this, target, null, length);
        return true;
    }

    private void verifyAndFinish(FileChecksum checksum, File target, File part, long length) throws IOException {
        if (checksum.verifyStable(part, () -> canceled) != length) throw new IOException("download part changed during verification");
        task.finishVerified(this, target, part, length);
    }

    private DownloadRetry newRetry(FileChecksum checksum, long offset, String etag) throws IOException {
        checkCanceled();
        if (request == null) throw new IOException("download request could not be restored");
        Call next = request.getConfiguredRawCall(builder -> {
            builder.removeHeader(HttpHeaders.HEAD_KEY_RANGE).removeHeader("If-Range")
                    .header(HttpHeaders.HEAD_KEY_ACCEPT_ENCODING, "identity").tag(FileChecksum.class, checksum);
            if (offset > 0) {
                builder.header(HttpHeaders.HEAD_KEY_RANGE, "bytes=" + offset + "-");
                if (etag != null) builder.header("If-Range", etag);
            }
        });
        if (next.request().tag(FileChecksum.class) != checksum) {
            throw new IOException("custom getRawCall() must apply configureRawRequest() for verified downloads");
        }
        return new DownloadRetry(request, next);
    }

    private long transfer(InputStream input, RandomAccessFile output, long offset, long responseEnd) throws IOException {
        byte[] buffer = new byte[8192];
        while (true) {
            checkCanceled();
            int length;
            try {
                length = input.read(buffer);
            } catch (IOException error) {
                throw DownloadReadException.mark(error);
            }
            checkCanceled();
            if (length == -1) break;
            if (responseEnd >= 0 && length > responseEnd - offset) throw new BadRangeException("download exceeded response length");
            output.write(buffer, 0, length);
            offset += length;
            task.updateVerifiedBytes(this, length);
        }
        if (responseEnd >= 0 && offset != responseEnd) {
            throw DownloadReadException.mark(new EOFException("download response ended early"));
        }
        return offset;
    }

    private static String strongETag(String etag) {
        return etag != null && etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"") ? etag : null;
    }

    static Range parseRange(String header, long offset, long bodyLength, long previousTotal) throws BadRangeException {
        Matcher matcher = CONTENT_RANGE.matcher(header == null ? "" : header);
        if (matcher.matches()) {
            try {
                long start = Long.parseLong(matcher.group(1));
                long end = Long.parseLong(matcher.group(2));
                long total = Long.parseLong(matcher.group(3));
                if (start == offset && end >= start && end < total
                        && (offset == 0 || previousTotal < 0 || previousTotal == total)
                        && (bodyLength < 0 || bodyLength == end - start + 1)) {
                    return new Range(end + 1, total);
                }
            } catch (NumberFormatException invalid) {
                throw new BadRangeException("invalid download Content-Range: " + header);
            }
        }
        throw new BadRangeException("unexpected download Content-Range: " + header);
    }

    static final class Range {
        final long endExclusive;
        final long totalSize;

        Range(long endExclusive, long totalSize) {
            this.endExclusive = endExclusive;
            this.totalSize = totalSize;
        }
    }

    static final class BadRangeException extends IOException {
        BadRangeException(String message) {
            super(message);
        }
    }
}
