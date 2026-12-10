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
package top.jessi.okgo.cache.policy;

import android.graphics.Bitmap;
import android.os.SystemClock;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import top.jessi.okgo.OK;
import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.cache.CacheMode;
import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.callback.FileCallback;
import top.jessi.okgo.convert.Converter;
import top.jessi.okgo.db.CacheManager;
import top.jessi.okgo.exception.DownloadReadException;
import top.jessi.okgo.exception.HttpException;
import top.jessi.okgo.host.HostManager;
import top.jessi.okgo.model.Response;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.request.base.LocalHostFailover;
import top.jessi.okgo.utils.HeaderParser;
import top.jessi.okgo.utils.HttpUtils;
import okhttp3.Call;
import okhttp3.Headers;

public abstract class BaseCachePolicy<T> implements CachePolicy<T> {

    protected Request<T, ? extends Request> request;
    protected volatile boolean canceled;
    protected volatile int currentRetryCount = 0;
    protected boolean executed;
    protected volatile Call rawCall;
    private LocalHostFailover localFailover;
    private LocalHostFailover.Pending pendingExecution;
    private LocalHostFailover.Pending downloadExecution;
    private Runnable pendingDownloadRetry;
    private Callback<T> executionCallback;
    protected Callback<T> mCallback;
    protected CacheEntity<T> cacheEntity;
    /** 是否已切换到默认主机地址（终结状态，不再转移） */
    protected boolean mUsingDefaultHost;

    public BaseCachePolicy(Request<T, ? extends Request> request) {
        this.request = request;
    }

    public void setExecutionCallback(Callback<T> callback) {
        executionCallback = callback;
    }

    public synchronized void beginLocalExecution() {
        if (pendingExecution == null && !request.getLocalHosts().isEmpty()) {
            pendingExecution = LocalHostFailover.registerPending(request.getEffectiveClient(), request.getTag(),
                    new Runnable() {
                        @Override
                        public void run() {
                            BaseCachePolicy.this.cancel();
                        }
                    });
        }
    }

    public synchronized void finishLocalPreparation() {
        if (pendingExecution != null) {
            pendingExecution.close();
            pendingExecution = null;
        }
    }

    protected void runRequestOnUiThread(final Runnable runnable) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (isCanceled()) return;
                    runnable.run();
                } finally {
                    finishLocalPreparation();
                }
            }
        });
    }

    protected void runCallbackOnUiThread(final Runnable runnable) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!isCanceled()) runnable.run();
            }
        });
    }

    @Override
    public boolean onAnalysisResponse(Call call, okhttp3.Response response) {
        return false;
    }

    @Override
    public CacheEntity<T> prepareCache() {
        //check the config of cache
        if (request.getCacheKey() == null) {
            request.cacheKey(HttpUtils.createUrlFromParams(request.getBaseUrl(), request.getParams().urlParamsMap));
        }
        if (request.getCacheMode() == null) {
            request.cacheMode(CacheMode.NO_CACHE);
        }

        CacheMode cacheMode = request.getCacheMode();
        if (cacheMode != CacheMode.NO_CACHE) {
            //noinspection unchecked
            cacheEntity = (CacheEntity<T>) CacheManager.getInstance().get(request.getCacheKey());
            HeaderParser.addCacheHeaders(request, cacheEntity, cacheMode);
            if (cacheEntity != null && cacheEntity.checkExpire(cacheMode, request.getCacheTime(), System.currentTimeMillis())) {
                cacheEntity.setExpire(true);
            }
        }

        // DEFAULT 模式下过期数据仍可用于条件请求的 304 验证，不能提前丢弃。
        if (cacheEntity == null || (cacheEntity.isExpire() && cacheMode != CacheMode.DEFAULT)
                || cacheEntity.getData() == null || cacheEntity.getResponseHeaders() == null) {
            cacheEntity = null;
        }
        return cacheEntity;
    }

    @Override
    public synchronized Call prepareRawCall() throws Throwable {
        if (executed) throw HttpException.COMMON("Already executed!");
        executed = true;
        rawCall = request.getRawCall(executionCallback);
        if (canceled) rawCall.cancel();
        return rawCall;
    }

    private synchronized void prepareLocalFailover() {
        if (localFailover == null && !request.getLocalHosts().isEmpty()) {
            localFailover = request.newLocalHostFailover(rawCall);
            if (canceled || rawCall.isCanceled()) localFailover.cancel();
        }
    }

    protected Response<T> requestNetworkSync() {
        prepareLocalFailover();
        if (localFailover != null) {
            try {
                return requestLocalNetworkSync();
            } finally {
                localFailover.close();
            }
        }
        try {
            okhttp3.Response response = rawCall.execute();
            int responseCode = response.code();

            //network error
            if (responseCode == 404 || responseCode >= 500) {
                return Response.error(false, rawCall, response, HttpException.NET_ERROR());
            }

            if (responseCode == 304 && request.getCacheMode() == CacheMode.DEFAULT) {
                if (response.body() != null) response.body().close();
                return Response.success(false, null, rawCall, response);
            }
            T body = request.getConverter(executionCallback).convertResponse(response);
            //save cache when request is successful
            saveCache(response.headers(), body);
            return Response.success(false, body, rawCall, response);
        } catch (Throwable throwable) {
            if (canceled || rawCall.isCanceled() || !LocalHostFailover.canReplay(rawCall)) {
                return Response.error(false, rawCall, null, throwable);
            }
            if (throwable instanceof SocketTimeoutException && currentRetryCount < request.getRetryCount()) {
                currentRetryCount++;
                rawCall = request.getRawCall(executionCallback);
                if (canceled) {
                    rawCall.cancel();
                } else {
                    return requestNetworkSync();
                }
            } else if (switchToNextHost()) {
                // 切换到下一个可用主机地址后重试
                return requestNetworkSync();
            }
            return Response.error(false, rawCall, null, throwable);
        }
    }

    private Response<T> requestLocalNetworkSync() {
        while (true) {
            Call call = rawCall;
            final okhttp3.Response response;
            try {
                response = call.execute();
            } catch (IOException e) {
                if (advanceLocal(call, e)) continue;
                return Response.error(false, call, null, e);
            } catch (Throwable e) {
                return Response.error(false, call, null, e);
            }
            try {
                int code = response.code();
                if (code == 404 || code >= 500) {
                    return Response.error(false, call, response, HttpException.NET_ERROR());
                }
                if (code == 304 && request.getCacheMode() == CacheMode.DEFAULT) {
                    if (response.body() != null) response.body().close();
                    return Response.success(false, null, call, response);
                }
                T body = request.getConverter(executionCallback).convertResponse(response);
                saveCache(response.headers(), body);
                return Response.success(false, body, call, response);
            } catch (Throwable e) {
                return Response.error(false, call, response, e);
            }
        }
    }

    private synchronized boolean advanceLocal(Call failed, IOException error) {
        if (canceled || failed.isCanceled()) return false;
        Call next = localFailover.next(failed, error);
        if (next == null) return false;
        rawCall = next;
        return true;
    }

    private static boolean isTransientConnectionFailure(IOException error) {
        return error instanceof SocketTimeoutException || error instanceof SocketException
                || error instanceof UnknownHostException || error instanceof EOFException
                || error.getCause() instanceof EOFException;
    }

    protected synchronized void beginDownloadExecution() {
        if (isCanceled() || downloadExecution != null) return;
        // 本地校验及等待重试时仍允许通过 tag 或 cancelAll 取消。
        downloadExecution = LocalHostFailover.registerPending(request.getEffectiveClient(),
                rawCall.request().tag(), this::cancel);
    }

    protected synchronized void finishAsyncExecution() {
        if (pendingDownloadRetry != null) {
            OK.getInstance().getDelivery().removeCallbacks(pendingDownloadRetry);
            pendingDownloadRetry = null;
        }
        if (downloadExecution != null) {
            downloadExecution.close();
            downloadExecution = null;
        }
        if (localFailover != null) localFailover.close();
    }

    private synchronized boolean scheduleDownloadRetry(Call failed, okhttp3.Callback callback) {
        if (rawCall != failed || isCanceled()) return false;

        Call next;
        if (localFailover != null) {
            next = localFailover.retryCurrentHost(failed);
            if (next == null) return false;
        } else {
            if (currentRetryCount >= request.getRetryCount()) return false;
            next = failed.clone();
        }

        pendingDownloadRetry = () -> enqueueDownloadRetry(next, callback);
        long now = SystemClock.uptimeMillis();
        long delay = Math.min(request.getDownloadRetryDelayMillis(), Long.MAX_VALUE - now);
        if (!OK.getInstance().getDelivery().postAtTime(pendingDownloadRetry, now + delay)) {
            pendingDownloadRetry = null;
            return false;
        }
        if (localFailover == null) currentRetryCount++;
        return true;
    }

    private synchronized void enqueueDownloadRetry(Call next, okhttp3.Callback callback) {
        pendingDownloadRetry = null;
        if (isCanceled() || next.isCanceled()) {
            finishAsyncExecution();
            return;
        }
        rawCall = next;
        try {
            next.enqueue(callback);
        } catch (RuntimeException failure) {
            finishAsyncExecution();
            onError(Response.error(false, next, null, failure));
        } catch (Error failure) {
            finishAsyncExecution();
            throw failure;
        }
    }

    private boolean advanceAfterConnectionFailure(Call call, IOException error, boolean fileDownload) {
        if (localFailover != null) return advanceLocal(call, error);
        if (!LocalHostFailover.canReplay(call)) return false;
        if (!fileDownload && error instanceof SocketTimeoutException && currentRetryCount < request.getRetryCount()) {
            currentRetryCount++;
            rawCall = request.getRawCall(executionCallback);
            return true;
        }
        return switchToNextHost();
    }

    protected void requestNetworkAsync() {
        if (isCanceled()) return;
        prepareLocalFailover();
        Callback<?> downloadCallback = rawCall.request().tag(FileCallback.class);
        boolean fileDownload = downloadCallback != null && downloadCallback == executionCallback;
        if (fileDownload) beginDownloadExecution();

        okhttp3.Callback networkCallback = new okhttp3.Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                boolean retrying = false;
                try {
                    synchronized (BaseCachePolicy.this) {
                        if (canceled || call.isCanceled()) return;
                        if (fileDownload && isTransientConnectionFailure(e) && scheduleDownloadRetry(call, this)) {
                            retrying = true;
                            return;
                        }
                        if (advanceAfterConnectionFailure(call, e, fileDownload)) {
                            rawCall.enqueue(this);
                            retrying = true;
                            return;
                        }
                    }
                    if (!canceled && !call.isCanceled()) onError(Response.error(false, call, null, e));
                } finally {
                    if (!retrying) finishAsyncExecution();
                }
            }

            @Override
            public void onResponse(Call call, okhttp3.Response response) throws IOException {
                if (!fileDownload && localFailover != null) localFailover.close();
                boolean retrying = false;
                try {
                    if (isCanceled() || call.isCanceled()) {
                        if (response.body() != null) response.body().close();
                        return;
                    }
                    int responseCode = response.code();
                    if (responseCode == 404 || responseCode >= 500) {
                        onError(Response.error(false, call, response, HttpException.NET_ERROR()));
                        return;
                    }
                    if (onAnalysisResponse(call, response)) return;

                    boolean retryReadFailure = false;
                    try {
                        Converter<T> converter = request.getConverter(executionCallback);
                        retryReadFailure = fileDownload && converter == downloadCallback;
                        T body = converter.convertResponse(response);
                        saveCache(response.headers(), body);
                        onSuccess(Response.success(false, body, call, response));
                    } catch (Throwable throwable) {
                        if (retryReadFailure && response.isSuccessful() && DownloadReadException.isReadFailure(throwable)
                                && scheduleDownloadRetry(call, this)) {
                            retrying = true;
                            return;
                        }
                        onError(Response.error(false, call, response, throwable));
                    }
                } finally {
                    if (!retrying) finishAsyncExecution();
                }
            }
        };
        try {
            rawCall.enqueue(networkCallback);
        } catch (RuntimeException | Error failure) {
            finishAsyncExecution();
            throw failure;
        }
    }

    /**
     * 切换到下一个可用的主机地址（故障转移）。
     * <p>
     * 仅对池注入的请求生效：先移除失败的地址，再取池中的下一个；
     * 池空后切换到默认地址（终结状态），默认地址失败则返回 false。
     *
     * @return true 表示已切换并重建请求，可以重试；false 表示无法继续转移
     */
    private boolean switchToNextHost() {
        if (!request.isUrlFromPool()) {
            // 用户指定的地址不参与故障转移
            return false;
        }
        if (mUsingDefaultHost) {
            // 已经用过默认地址，终止转移
            return false;
        }
        HostManager hostManager = OK.getInstance().getHostManager();
        hostManager.removeHost(request.getUsedHost());
        if (hostManager.hasNext()) {
            request.updateUrl(hostManager.getHost());
        } else {
            // 池已空，切换到默认地址（兜底）
            String defaultHost = hostManager.getDefaultHost();
            if (defaultHost == null) {
                return false;
            }
            mUsingDefaultHost = true;
            request.updateUrl(defaultHost);
        }
        currentRetryCount = 0;
        rawCall = request.getRawCall(executionCallback);
        if (canceled) {
            rawCall.cancel();
        }
        return true;
    }

    /**
     * 请求成功后根据缓存模式，更新缓存数据
     *
     * @param headers 响应头
     * @param data    响应数据
     */
    private void saveCache(Headers headers, T data) {
        if (request.getCacheMode() == CacheMode.NO_CACHE) return;    //不需要缓存,直接返回
        if (data instanceof Bitmap) return;             //Bitmap没有实现Serializable,不能缓存

        CacheEntity<T> cache = HeaderParser.createCacheEntity(headers, data, request.getCacheMode(), request.getCacheKey());
        if (cache == null) {
            //服务器不需要缓存，移除本地缓存
            CacheManager.getInstance().remove(request.getCacheKey());
        } else {
            //缓存命中，更新缓存
            CacheManager.getInstance().replace(request.getCacheKey(), cache);
        }
    }

    protected void runOnUiThread(Runnable run) {
        OK.getInstance().getDelivery().post(run);
    }

    @Override
    public boolean isExecuted() {
        return executed;
    }

    @Override
    public synchronized void cancel() {
        canceled = true;
        if (localFailover != null) localFailover.cancel();
        if (rawCall != null) {
            rawCall.cancel();
        }
        finishLocalPreparation();
        finishAsyncExecution();
    }

    @Override
    public boolean isCanceled() {
        if (canceled) return true;
        synchronized (this) {
            return rawCall != null && rawCall.isCanceled();
        }
    }
}
