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
package top.jessi.okgo;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.cache.CacheMode;
import top.jessi.okgo.cookie.CookieJarImpl;
import top.jessi.okgo.https.HttpsUtils;
import top.jessi.okgo.interceptor.HttpLoggingInterceptor;
import top.jessi.okgo.model.HttpHeaders;
import top.jessi.okgo.model.HttpParams;
import top.jessi.okgo.request.DeleteRequest;
import top.jessi.okgo.request.GetRequest;
import top.jessi.okgo.request.HeadRequest;
import top.jessi.okgo.request.OptionsRequest;
import top.jessi.okgo.request.PatchRequest;
import top.jessi.okgo.request.PostRequest;
import top.jessi.okgo.request.PutRequest;
import top.jessi.okgo.request.TraceRequest;
import top.jessi.okgo.request.base.LocalHostFailover;
import top.jessi.okgo.host.HostManager;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.ILog;

/**
 * 2024.06.17
 * 1.更换日志打印至ILog框架，更加灵活控制日志输出
 */
public class OK {
    public static final long DEFAULT_MILLISECONDS = 15000;      // 默认的超时时间
    public static long REFRESH_TIME = 300;                      // 回调刷新时间（单位ms）

    private Application context;            // 全局上下文
    private final Handler mDelivery;        // 用于在主线程执行的调度器
    private OkHttpClient okHttpClient;      // ok请求的客户端
    private HttpParams mCommonParams;       // 全局公共请求参数
    private HttpHeaders mCommonHeaders;     // 全局公共请求头
    private int mRetryCount;                // 全局超时重试次数
    private CacheMode mCacheMode;           // 全局缓存模式
    private long mCacheTime;                // 全局缓存过期时间, 默认永不过期

    private OK() {
        mDelivery = new Handler(Looper.getMainLooper());
        mRetryCount = 1;
        mCacheTime = CacheEntity.CACHE_NEVER_EXPIRE;
        mCacheMode = CacheMode.NO_CACHE;

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor();
        loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
        builder.addInterceptor(loggingInterceptor);

        builder.readTimeout(OK.DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.writeTimeout(OK.DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.connectTimeout(OK.DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);

        HttpsUtils.SSLParams sslParams = HttpsUtils.getSslSocketFactory();
        builder.sslSocketFactory(sslParams.sSLSocketFactory, sslParams.trustManager);
        builder.hostnameVerifier(HttpsUtils.UnSafeHostnameVerifier);
        okHttpClient = builder.build();
    }

    public static OK getInstance() {
        return OkGoHolder.holder;
    }

    private static class OkGoHolder {
        private static final OK holder = new OK();
    }

    /**
     * 获取主机地址管理器
     */
    public static HostManager getHostManager() {
        return HostManager.getInstance();
    }

    /**
     * 添加主机地址（每次调用都是追加，首次调用同样适用）。
     * <p>
     * 首次调用：集合的最后一个元素作为默认地址（兜底，永不移除），其余元素作为故障转移池。
     * 例如：addHosts([A, B, C]) => 默认地址 = C，故障转移池 = [A, B]。
     * <p>
     * 后续调用：新元素插入到故障转移池的头部（优先使用），默认地址保持不变。
     * 例如：再次 addHosts([D, E]) => 故障转移池 = [D, E, A, B]，默认地址仍为 C。
     * <p>
     * 至少调用一次，否则 {@link #post()} 等无参请求会抛出异常。
     */
    public OK addHosts(Collection<String> hosts) {
        getHostManager().addHosts(hosts);
        return this;
    }

    /**
     * 恢复主机地址池（清空池和默认地址后，重新调用 {@link #addHosts(Collection)}）
     */
    public OK resetHosts(Collection<String> hosts) {
        getHostManager().reset(hosts);
        return this;
    }

    /**
     * 获取当前所有主机地址列表（故障转移池 + 默认地址）。
     * <p>
     * 顺序为：池中的地址（新 → 旧）在前，默认地址在最后。
     * 例如：池 [A, B]，默认 C，则返回 [A, B, C]。未配置时返回空列表。
     */
    public List<String> getHosts() {
        return getHostManager().getHosts();
    }

    /**
     * get请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> GetRequest<T> get() {
        return new GetRequest<>(null);
    }

    /**
     * get请求
     */
    public static <T> GetRequest<T> get(String url) {
        return new GetRequest<>(url);
    }

    /**
     * post请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> PostRequest<T> post() {
        return new PostRequest<>(null);
    }

    /**
     * post请求
     */
    public static <T> PostRequest<T> post(String url) {
        return new PostRequest<>(url);
    }

    /**
     * put请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> PutRequest<T> put() {
        return new PutRequest<>(null);
    }

    /**
     * put请求
     */
    public static <T> PutRequest<T> put(String url) {
        return new PutRequest<>(url);
    }

    /**
     * head请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> HeadRequest<T> head() {
        return new HeadRequest<>(null);
    }

    /**
     * head请求
     */
    public static <T> HeadRequest<T> head(String url) {
        return new HeadRequest<>(url);
    }

    /**
     * delete请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> DeleteRequest<T> delete() {
        return new DeleteRequest<>(null);
    }

    /**
     * delete请求
     */
    public static <T> DeleteRequest<T> delete(String url) {
        return new DeleteRequest<>(url);
    }

    /**
     * options请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> OptionsRequest<T> options() {
        return new OptionsRequest<>(null);
    }

    /**
     * options请求
     */
    public static <T> OptionsRequest<T> options(String url) {
        return new OptionsRequest<>(url);
    }

    /**
     * patch请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> PatchRequest<T> patch() {
        return new PatchRequest<>(null);
    }

    /**
     * patch请求
     */
    public static <T> PatchRequest<T> patch(String url) {
        return new PatchRequest<>(url);
    }

    /**
     * trace请求（不指定地址，使用 {@link HostManager} 中配置的地址）
     */
    public static <T> TraceRequest<T> trace() {
        return new TraceRequest<>(null);
    }

    /**
     * trace请求
     */
    public static <T> TraceRequest<T> trace(String url) {
        return new TraceRequest<>(url);
    }

    /**
     * 必须在全局Application先调用，获取context上下文，否则缓存无法使用
     */
    public OK init(Application app) {
        context = app;
        return this;
    }

    /**
     * 获取全局上下文
     */
    public Context getContext() {
        HttpUtils.checkNotNull(context, "please call OkGo.getInstance().init() first in application!");
        return context;
    }

    public Handler getDelivery() {
        return mDelivery;
    }

    public OkHttpClient getOkHttpClient() {
        HttpUtils.checkNotNull(okHttpClient, "please call OkGo.getInstance().setOkHttpClient() first in application!");
        return okHttpClient;
    }

    /**
     * 必须设置
     */
    public OK setOkHttpClient(OkHttpClient okHttpClient) {
        HttpUtils.checkNotNull(okHttpClient, "okHttpClient == null");
        this.okHttpClient = okHttpClient;
        return this;
    }

    /**
     * 获取全局的cookie实例
     */
    public CookieJarImpl getCookieJar() {
        return (CookieJarImpl) okHttpClient.cookieJar();
    }

    /**
     * 超时重试次数
     */
    public OK setRetryCount(int retryCount) {
        if (retryCount < 0) throw new IllegalArgumentException("retryCount must > 0");
        mRetryCount = retryCount;
        return this;
    }

    public OK setLogShow(boolean isShow) {
        ILog.setIsSecurityLog(isShow);
        return this;
    }

    /**
     * 超时重试次数
     */
    public int getRetryCount() {
        return mRetryCount;
    }

    /**
     * 全局的缓存模式
     */
    public OK setCacheMode(CacheMode cacheMode) {
        mCacheMode = cacheMode;
        return this;
    }

    /**
     * 获取全局的缓存模式
     */
    public CacheMode getCacheMode() {
        return mCacheMode;
    }

    /**
     * 全局的缓存过期时间
     */
    public OK setCacheTime(long cacheTime) {
        if (cacheTime <= -1) cacheTime = CacheEntity.CACHE_NEVER_EXPIRE;
        mCacheTime = cacheTime;
        return this;
    }

    /**
     * 获取全局的缓存过期时间
     */
    public long getCacheTime() {
        return mCacheTime;
    }

    /**
     * 获取全局公共请求参数
     */
    public HttpParams getCommonParams() {
        return mCommonParams;
    }

    /**
     * 添加全局公共请求参数
     */
    public OK addCommonParams(HttpParams commonParams) {
        if (mCommonParams == null) mCommonParams = new HttpParams();
        mCommonParams.put(commonParams);
        return this;
    }

    /**
     * 获取全局公共请求头
     */
    public HttpHeaders getCommonHeaders() {
        return mCommonHeaders;
    }

    /**
     * 添加全局公共请求参数
     */
    public OK addCommonHeaders(HttpHeaders commonHeaders) {
        if (mCommonHeaders == null) mCommonHeaders = new HttpHeaders();
        mCommonHeaders.put(commonHeaders);
        return this;
    }

    /**
     * 根据Tag取消请求
     */
    public void cancelTag(Object tag) {
        if (tag == null) return;
        LocalHostFailover.cancel(getOkHttpClient(), tag, false);
        for (Call call : getOkHttpClient().dispatcher().queuedCalls()) {
            if (tag.equals(call.request().tag())) {
                call.cancel();
            }
        }
        for (Call call : getOkHttpClient().dispatcher().runningCalls()) {
            if (tag.equals(call.request().tag())) {
                call.cancel();
            }
        }
    }

    /**
     * 根据Tag取消请求
     */
    public static void cancelTag(OkHttpClient client, Object tag) {
        if (client == null || tag == null) return;
        LocalHostFailover.cancel(client, tag, false);
        for (Call call : client.dispatcher().queuedCalls()) {
            if (tag.equals(call.request().tag())) {
                call.cancel();
            }
        }
        for (Call call : client.dispatcher().runningCalls()) {
            if (tag.equals(call.request().tag())) {
                call.cancel();
            }
        }
    }

    /**
     * 取消所有请求请求
     */
    public void cancelAll() {
        LocalHostFailover.cancel(getOkHttpClient(), null, true);
        for (Call call : getOkHttpClient().dispatcher().queuedCalls()) {
            call.cancel();
        }
        for (Call call : getOkHttpClient().dispatcher().runningCalls()) {
            call.cancel();
        }
    }

    /**
     * 取消所有请求请求
     */
    public static void cancelAll(OkHttpClient client) {
        if (client == null) return;
        LocalHostFailover.cancel(client, null, true);
        for (Call call : client.dispatcher().queuedCalls()) {
            call.cancel();
        }
        for (Call call : client.dispatcher().runningCalls()) {
            call.cancel();
        }
    }
}
