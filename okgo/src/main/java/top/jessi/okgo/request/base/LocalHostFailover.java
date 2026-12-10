package top.jessi.okgo.request.base;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;

/** 每次执行独立持有的局部故障转移状态。 */
public final class LocalHostFailover implements AutoCloseable {
    private static final Set<LocalHostFailover> ACTIVE = new HashSet<>();
    private static final Set<Pending> PENDING = new HashSet<>();
    private final OkHttpClient client;
    private final okhttp3.Request initialRequest;
    private final List<String> hosts;
    private final int retryLimit;
    private int hostIndex;
    private int retries;
    private Call currentCall;
    private boolean canceled;

    public LocalHostFailover(OkHttpClient client, Call initialCall, List<String> hosts, int retryLimit) {
        this.client = client;
        this.initialRequest = initialCall.request();
        this.hosts = hosts;
        this.retryLimit = retryLimit;
        this.currentCall = initialCall;
        synchronized (ACTIVE) {
            ACTIVE.add(this);
        }
    }

    /** 已取消或请求体不可重放时不再创建 Call。 */
    public synchronized Call next(Call failed, IOException error) {
        if (canceled || failed.isCanceled()) return null;
        if (!canReplay(failed)) return null;
        if (error instanceof SocketTimeoutException) {
            Call retry = retryCurrentHost(failed);
            if (retry != null) return retry;
        }
        if (hostIndex >= hosts.size()) return null;
        HttpUrl host = HttpUrl.get(hosts.get(hostIndex++));
        HttpUrl url = initialRequest.url().newBuilder()
                .scheme(host.scheme()).host(host.host()).port(host.port()).build();
        retries = 0;
        okhttp3.Request next = initialRequest.newBuilder().url(url)
                .removeHeader("Host").removeHeader("Authorization")
                .removeHeader("Proxy-Authorization").removeHeader("Cookie").build();
        currentCall = client.newCall(next);
        return currentCall;
    }

    public synchronized Call retryCurrentHost(Call failed) {
        if (canceled || failed != currentCall || failed.isCanceled()
                || retries >= retryLimit || !canReplay(failed)) return null;
        retries++;
        currentCall = failed.clone();
        return currentCall;
    }

    public static boolean canReplay(Call call) {
        RequestBody body = call.request().body();
        return body == null || (!body.isOneShot() && !body.isDuplex());
    }

    public synchronized void cancel() {
        canceled = true;
        currentCall.cancel();
    }

    @Override
    public void close() {
        synchronized (ACTIVE) {
            ACTIVE.remove(this);
        }
    }

    /** 从公开执行入口登记准备中的请求，直到网络 Call 接管取消或请求结束。 */
    public static final class Pending implements AutoCloseable {
        private final OkHttpClient client;
        private final Object tag;
        private final Runnable cancelAction;

        private Pending(OkHttpClient client, Object tag, Runnable cancelAction) {
            this.client = client;
            this.tag = tag;
            this.cancelAction = cancelAction;
            synchronized (ACTIVE) {
                PENDING.add(this);
            }
        }

        @Override
        public void close() {
            synchronized (ACTIVE) {
                PENDING.remove(this);
            }
        }
    }

    public static Pending registerPending(OkHttpClient client, Object tag, Runnable cancelAction) {
        return new Pending(client, tag, cancelAction);
    }

    /** 同时覆盖尚未进入 OkHttp 调度队列的主机切换和延迟重试。 */
    public static void cancel(OkHttpClient client, Object tag, boolean all) {
        if (client == null || (!all && tag == null)) return;
        List<LocalHostFailover> snapshot;
        List<Pending> pending;
        synchronized (ACTIVE) {
            snapshot = new ArrayList<>(ACTIVE);
            pending = new ArrayList<>(PENDING);
        }
        for (Pending execution : pending) {
            if (execution.client == client && (all || tag.equals(execution.tag))) {
                execution.cancelAction.run();
            }
        }
        for (LocalHostFailover execution : snapshot) {
            if (execution.client == client && (all || tag.equals(execution.initialRequest.tag()))) {
                execution.cancel();
            }
        }
    }
}
