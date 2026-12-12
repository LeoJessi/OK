package top.jessi.okserver.download;

import android.os.SystemClock;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import okhttp3.Call;
import okhttp3.Response;
import top.jessi.okgo.request.base.LocalHostFailover;
import top.jessi.okgo.request.base.Request;

/** 单次下载请求的重试状态；等待期间可由任务取消。 */
final class DownloadRetry implements AutoCloseable {
    private final Request<?, ? extends Request> request;
    private final LocalHostFailover failover;
    private volatile Call call;
    private volatile boolean canceled;
    private int retries;

    DownloadRetry(Request<?, ? extends Request> request, Call initial) {
        this.request = request;
        call = initial;
        failover = request.getLocalHosts().isEmpty() ? null : request.newLocalHostFailover(initial);
    }

    Response execute() throws IOException {
        while (true) {
            checkCanceled();
            Call current = call;
            try {
                return current.execute();
            } catch (IOException error) {
                checkCanceled();
                if (isTransient(error) && retryCurrent()) continue;
                Call next = failover == null ? null : failover.next(current, error);
                if (next == null) throw error;
                copyTimeout(current, next);
                call = next;
                retries = 0;
            }
        }
    }

    /** 响应体读取失败时与 FileCallback 一样仅重试当前 host。 */
    boolean retryRead() throws IOException {
        checkCanceled();
        return retryCurrent();
    }

    private boolean retryCurrent() throws IOException {
        Call current = call;
        if (current.isCanceled() || !LocalHostFailover.canReplay(current)) return false;
        Call next;
        if (failover != null) {
            next = failover.retryCurrentHost(current);
            if (next == null) return false;
        } else {
            if (retries >= request.getRetryCount()) return false;
            next = current.clone();
            retries++;
        }
        copyTimeout(current, next);
        call = next;
        awaitRetry();
        return true;
    }

    private synchronized void awaitRetry() throws IOException {
        long delay = request.getDownloadRetryDelayMillis();
        long now = SystemClock.uptimeMillis();
        long deadline = now + Math.min(delay, Long.MAX_VALUE - now);
        while (!canceled && (now = SystemClock.uptimeMillis()) < deadline) {
            try {
                wait(deadline - now);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("download retry interrupted");
            }
        }
        checkCanceled();
    }

    void cancel() {
        canceled = true;
        Call current = call;
        if (current != null) current.cancel();
        if (failover != null) failover.cancel();
        synchronized (this) {
            notifyAll();
        }
    }

    private void checkCanceled() throws InterruptedIOException {
        if (canceled) throw new InterruptedIOException("download canceled");
    }

    private static boolean isTransient(IOException error) {
        return error instanceof SocketTimeoutException || error instanceof SocketException
                || error instanceof UnknownHostException || error instanceof EOFException
                || error.getCause() instanceof EOFException;
    }

    private static void copyTimeout(Call from, Call to) {
        to.timeout().timeout(from.timeout().timeoutNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
        if (from.timeout().hasDeadline()) to.timeout().deadlineNanoTime(from.timeout().deadlineNanoTime());
    }

    @Override
    public void close() {
        if (failover != null) failover.close();
    }
}
