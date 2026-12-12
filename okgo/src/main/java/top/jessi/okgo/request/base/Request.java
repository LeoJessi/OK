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
package top.jessi.okgo.request.base;

import android.text.TextUtils;

import java.io.IOException;
import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import top.jessi.okgo.OK;
import top.jessi.okgo.adapter.AdapterParam;
import top.jessi.okgo.adapter.CacheCall;
import top.jessi.okgo.adapter.Call;
import top.jessi.okgo.adapter.CallAdapter;
import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.cache.CacheMode;
import top.jessi.okgo.cache.policy.CachePolicy;
import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.callback.FileCallback;
import top.jessi.okgo.convert.Converter;
import top.jessi.okgo.model.HttpHeaders;
import top.jessi.okgo.model.HttpMethod;
import top.jessi.okgo.model.HttpParams;
import top.jessi.okgo.utils.HttpUtils;
import okhttp3.OkHttpClient;
import okhttp3.HttpUrl;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 所有请求的基类，其中泛型 R 主要用于属性设置方法后，返回对应的子类型，以便于实现链式调用
 */
public abstract class Request<T, R extends Request> implements Serializable {
    private static final long serialVersionUID = -7174118653689916252L;
    private static final long DEFAULT_DOWNLOAD_RETRY_DELAY_MILLIS = 2000L;

    protected String url;
    protected String baseUrl;
    private List<String> localHosts = new ArrayList<>();
    /** url 是否来自主机池注入（true=池注入，可参与故障转移；false=用户指定，不参与） */
    protected boolean mUrlFromPool;
    /** 当前实际使用的主机地址（供故障转移移除） */
    protected String mUsedHost;
    /** 主机地址是否已注入 */
    private boolean mHostInjected;
    /** 接口路径（相对路径，与主机地址拼接；为空表示只用主机地址） */
    protected String mApi;
    protected transient OkHttpClient client;
    protected transient Object tag;
    protected int retryCount;
    private Long downloadRetryDelayMillis;
    protected CacheMode cacheMode;
    protected String cacheKey;
    protected long cacheTime;                           //默认缓存的超时时间
    protected HttpParams params = new HttpParams();     //添加的param
    protected HttpHeaders headers = new HttpHeaders();  //添加的header

    protected transient okhttp3.Request mRequest;
    private transient RawRequestConfigurer rawRequestConfigurer;
    protected transient Call<T> call;
    protected transient Callback<T> callback;
    protected transient Converter<T> converter;
    protected transient CachePolicy<T> cachePolicy;
    protected transient ProgressRequestBody.UploadInterceptor uploadInterceptor;

    public Request(String url) {
        OK go = OK.getInstance();
        if (url == null) {
            // 未指定 url，必须使用主机池注入，若未配置则直接抛出异常
            if (!go.getHostManager().isConfigured()) {
                throw new IllegalStateException("Hosts 未配置，请先调用 OK.addHosts(...)");
            }
            String host = go.getHostManager().getHost();
            if (host == null) {
                throw new IllegalStateException("host is null, please call OK.addHosts(...) first");
            }
            mUrlFromPool = true;
            this.mUsedHost = host;
            this.baseUrl = buildUrl(host);
            this.url = this.baseUrl;
            mHostInjected = true;
        } else {
            mUrlFromPool = false;
            this.url = url;
            baseUrl = url;
        }
        //默认添加 Accept-Language
        String acceptLanguage = HttpHeaders.getAcceptLanguage();
        if (!TextUtils.isEmpty(acceptLanguage)) headers(HttpHeaders.HEAD_KEY_ACCEPT_LANGUAGE, acceptLanguage);
        //默认添加 User-Agent
        String userAgent = HttpHeaders.getUserAgent();
        if (!TextUtils.isEmpty(userAgent)) headers(HttpHeaders.HEAD_KEY_USER_AGENT, userAgent);
        //添加公共请求参数
        if (go.getCommonParams() != null) params(go.getCommonParams());
        if (go.getCommonHeaders() != null) headers(go.getCommonHeaders());
        //添加缓存模式
        retryCount = go.getRetryCount();
        cacheMode = go.getCacheMode();
        cacheTime = go.getCacheTime();
    }

    /**
     * 为显式 URL 配置请求专属的备用主机，按添加顺序尝试。
     * 主机仅允许包含 HTTP(S) 协议、主机和可选端口；禁止 HTTPS 降级。
     * 网络失败时可能重复发送请求，调用方须确保业务支持幂等。
     * 切换主机时移除显式 Host、Authorization、Proxy-Authorization 和 Cookie 请求头；
     * CookieJar、拦截器及 TLS 配置仍由 OkHttpClient 决定。
     * 自定义 Call 或 CachePolicy 需要自行实现故障转移。
     * 请求执行期间，可通过适配后的 Call 取消，也可通过匹配客户端的
     * OK.cancelTag 或 OK.cancelAll 取消整个备用主机切换过程。
     * 请在执行前完成主机、客户端和 tag 配置，不要在执行期间修改。
     */
    @SuppressWarnings("unchecked")
    public synchronized R addHosts(Collection<String> hosts) {
        if (mUrlFromPool) throw new IllegalStateException("local hosts require an explicit URL");
        if (hosts == null) throw new IllegalArgumentException("hosts == null");
        HttpUrl primary = HttpUrl.parse(baseUrl);
        final URI primaryUri;
        try {
            primaryUri = new URI(baseUrl);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid primary URL", e);
        }
        if (primary == null || !primary.username().isEmpty() || !primary.password().isEmpty()
                || primaryUri.getRawUserInfo() != null || primary.fragment() != null) {
            throw new IllegalArgumentException("invalid primary URL");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>(localHosts == null ? new ArrayList<String>() : localHosts);
        String primaryOrigin = primary.newBuilder().encodedPath("/").query(null).fragment(null).build().toString();
        for (String value : hosts) {
            if (value == null) throw new IllegalArgumentException("host == null");
            final URI uri;
            try {
                uri = new URI(value);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("invalid host: " + value, e);
            }
            HttpUrl host = HttpUrl.parse(value);
            String path = uri.getRawPath();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || (path != null && !path.isEmpty() && !path.equals("/"))) {
                throw new IllegalArgumentException("host must contain only scheme, host and port: " + value);
            }
            if (primary.isHttps() && !host.isHttps()) {
                throw new IllegalArgumentException("HTTPS to HTTP failover is not allowed");
            }
            String origin = host.newBuilder().encodedPath("/").query(null).fragment(null).build().toString();
            if (!origin.equals(primaryOrigin)) unique.add(origin);
        }
        localHosts = new ArrayList<>(unique);
        return (R) this;
    }

    public synchronized List<String> getLocalHosts() {
        return localHosts == null ? new ArrayList<>() : new ArrayList<>(localHosts);
    }

    public LocalHostFailover newLocalHostFailover(okhttp3.Call initialCall) {
        return new LocalHostFailover(getEffectiveClient(), initialCall, getLocalHosts(), retryCount);
    }

    public synchronized OkHttpClient getEffectiveClient() {
        return client != null ? client : OK.getInstance().getOkHttpClient();
    }

    @SuppressWarnings("unchecked")
    public R tag(Object tag) {
        this.tag = tag;
        return (R) this;
    }

    /** 设置超时重试次数。异步 GET 文件下载的临时网络故障也共用该次数。 */
    @SuppressWarnings("unchecked")
    public R retryCount(int retryCount) {
        if (retryCount < 0) throw new IllegalArgumentException("retryCount must > 0");
        this.retryCount = retryCount;
        return (R) this;
    }

    /** 异步 GET 文件下载的重试等待时间，单位为毫秒，默认 2000，传 0 时不等待。 */
    @SuppressWarnings("unchecked")
    public R downloadRetryDelay(long delayMillis) {
        if (delayMillis < 0) throw new IllegalArgumentException("download retry delay must be >= 0");
        downloadRetryDelayMillis = delayMillis;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R client(OkHttpClient client) {
        HttpUtils.checkNotNull(client, "OkHttpClient == null");

        this.client = client;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R call(Call<T> call) {
        HttpUtils.checkNotNull(call, "call == null");

        this.call = call;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R converter(Converter<T> converter) {
        HttpUtils.checkNotNull(converter, "converter == null");

        this.converter = converter;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R cacheMode(CacheMode cacheMode) {
        this.cacheMode = cacheMode;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R cachePolicy(CachePolicy<T> cachePolicy) {
        HttpUtils.checkNotNull(cachePolicy, "cachePolicy == null");

        this.cachePolicy = cachePolicy;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R cacheKey(String cacheKey) {
        HttpUtils.checkNotNull(cacheKey, "cacheKey == null");

        this.cacheKey = cacheKey;
        return (R) this;
    }

    /** 传入 -1 表示永久有效,默认值即为 -1 */
    @SuppressWarnings("unchecked")
    public R cacheTime(long cacheTime) {
        if (cacheTime <= -1) cacheTime = CacheEntity.CACHE_NEVER_EXPIRE;
        this.cacheTime = cacheTime;
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R headers(HttpHeaders headers) {
        this.headers.put(headers);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R headers(String key, String value) {
        headers.put(key, value);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R removeHeader(String key) {
        headers.remove(key);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R removeAllHeaders() {
        headers.clear();
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(HttpParams params) {
        this.params.put(params);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(Map<String, String> params, boolean... isReplace) {
        this.params.put(params, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, String value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, int value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, float value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, double value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, long value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, char value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R params(String key, boolean value, boolean... isReplace) {
        params.put(key, value, isReplace);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R addUrlParams(String key, List<String> values) {
        params.putUrlParams(key, values);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R removeParam(String key) {
        params.remove(key);
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R removeAllParams() {
        params.clear();
        return (R) this;
    }

    @SuppressWarnings("unchecked")
    public R uploadInterceptor(ProgressRequestBody.UploadInterceptor uploadInterceptor) {
        this.uploadInterceptor = uploadInterceptor;
        return (R) this;
    }

    /** 默认返回第一个参数 */
    public String getUrlParam(String key) {
        List<String> values = params.urlParamsMap.get(key);
        if (values != null && values.size() > 0) return values.get(0);
        return null;
    }

    /** 默认返回第一个参数 */
    public HttpParams.FileWrapper getFileParam(String key) {
        List<HttpParams.FileWrapper> values = params.fileParamsMap.get(key);
        if (values != null && values.size() > 0) return values.get(0);
        return null;
    }

    public HttpParams getParams() {
        return params;
    }

    public HttpHeaders getHeaders() {
        return headers;
    }

    public String getUrl() {
        return url;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /**
     * 设置接口路径（相对路径），与主机地址拼接成完整请求地址。
     * <p>
     * 例如：主机地址为 {@code http://abc.xyz:1234}，api 为 {@code super-search}，
     * 则实际请求地址为 {@code http://abc.xyz:1234/super-search}。
     * <p>
     * 仅对 {@code OK.post()} 等无参（池注入）请求生效，故障转移切换主机地址时 api 路径保持不变。
     * 若需指定完整地址，请使用 {@code OK.post(url)}。
     *
     * @param api 相对路径，可带或不带开头的 {@code /}
     */
    @SuppressWarnings("unchecked")
    public R api(String api) {
        if (api != null && (api.startsWith("http://") || api.startsWith("https://"))) {
            throw new IllegalArgumentException("api must be a relative path, not a complete url. Use OK.post(url) instead.");
        }
        this.mApi = api;
        // 若已注入主机地址，立即重新拼接，保证链式调用顺序无关
        if (mHostInjected && mUsedHost != null) {
            this.baseUrl = buildUrl(mUsedHost);
            this.url = this.baseUrl;
        }
        return (R) this;
    }

    public String getApi() {
        return mApi;
    }

    /** 将主机地址与接口路径拼接成完整地址（智能处理斜杠） */
    private String buildUrl(String host) {
        if (mApi == null || mApi.isEmpty()) return host;
        boolean hostEndSlash = host.endsWith("/");
        boolean apiStartSlash = mApi.startsWith("/");
        if (hostEndSlash && apiStartSlash) {
            return host + mApi.substring(1);
        }
        if (!hostEndSlash && !apiStartSlash) {
            return host + "/" + mApi;
        }
        return host + mApi;
    }

    /** url 是否来自主机池注入（true=可参与故障转移） */
    public boolean isUrlFromPool() {
        return mUrlFromPool;
    }

    /** 当前实际使用的主机地址（供故障转移移除） */
    public String getUsedHost() {
        return mUsedHost;
    }

    /** 更新主机地址（故障转移时由框架调用），内部会与 api 路径重新拼接 */
    public void updateUrl(String newHost) {
        this.mUsedHost = newHost;
        this.baseUrl = buildUrl(newHost);
        this.url = this.baseUrl;
        this.mHostInjected = true;
    }

    /** 构建请求前注入主机地址（仅对池注入的请求生效） */
    private void injectHostIfNeeded() {
        if (!mUrlFromPool || mHostInjected) return;
        String host = OK.getInstance().getHostManager().getHost();
        if (host == null) {
            throw new IllegalStateException("host is null, please call OK.addHosts(...) first");
        }
        this.mUsedHost = host;
        this.baseUrl = buildUrl(host);
        this.url = this.baseUrl;
        mHostInjected = true;
    }

    public Object getTag() {
        return tag;
    }

    public CacheMode getCacheMode() {
        return cacheMode;
    }

    public CachePolicy<T> getCachePolicy() {
        return cachePolicy;
    }

    public String getCacheKey() {
        return cacheKey;
    }

    public long getCacheTime() {
        return cacheTime;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public long getDownloadRetryDelayMillis() {
        return downloadRetryDelayMillis == null ? DEFAULT_DOWNLOAD_RETRY_DELAY_MILLIS : downloadRetryDelayMillis;
    }

    public okhttp3.Request getRequest() {
        return mRequest;
    }

    public synchronized void setCallback(Callback<T> callback) {
        this.callback = callback;
    }

    public Converter<T> getConverter() {
        Converter<T> result = converter != null ? converter : callback;
        return HttpUtils.checkNotNull(result, "converter == null, do you forget to call Request#converter(Converter<T>) ?");
    }

    /** 获取本次执行的转换器，同时保留子类对无参 getConverter() 的覆盖。 */
    public synchronized Converter<T> getConverter(Callback<T> executionCallback) {
        if (executionCallback == null) return getConverter();
        Callback<T> previous = callback;
        callback = executionCallback;
        try {
            return getConverter();
        } finally {
            callback = previous;
        }
    }

    public abstract HttpMethod getMethod();

    /** 根据不同的请求方式和参数，生成不同的RequestBody */
    protected abstract RequestBody generateRequestBody();

    /** 根据不同的请求方式，将RequestBody转换成Request对象 */
    public abstract okhttp3.Request generateRequest(RequestBody requestBody);

    /** 获取okhttp的同步call对象 */
    public synchronized okhttp3.Call getRawCall() {
        //构建请求体，返回call对象
        injectHostIfNeeded();
        RequestBody requestBody = generateRequestBody();
        if (requestBody != null) {
            ProgressRequestBody<T> progressRequestBody = new ProgressRequestBody<>(requestBody, callback);
            progressRequestBody.setInterceptor(uploadInterceptor);
            mRequest = generateRequest(progressRequestBody);
        } else {
            mRequest = generateRequest(null);
        }
        Callback<?> callbackView = callback;
        if (callbackView instanceof FileCallback && "GET".equals(mRequest.method())
                && (converter == null || converter == callbackView)) {
            mRequest = mRequest.newBuilder().tag(FileCallback.class, (FileCallback) callbackView).build();
        }
        mRequest = configureRawRequest(mRequest);
        if (client == null) client = OK.getInstance().getOkHttpClient();
        return client.newCall(mRequest);
    }

    public interface RawRequestConfigurer {
        void configure(okhttp3.Request.Builder builder);
    }

    /** 自行创建 Call 的子类可在 newCall 前调用此方法，应用当前执行专属的请求配置。 */
    protected final synchronized okhttp3.Request configureRawRequest(okhttp3.Request raw) {
        if (rawRequestConfigurer == null) return raw;
        okhttp3.Request.Builder builder = raw.newBuilder();
        rawRequestConfigurer.configure(builder);
        return builder.build();
    }

    /** 在构建实际 Call 前配置请求，同时保留子类的客户端和单次超时设置。 */
    public synchronized okhttp3.Call getConfiguredRawCall(RawRequestConfigurer configurer) {
        RawRequestConfigurer previous = rawRequestConfigurer;
        rawRequestConfigurer = configurer;
        try {
            return getRawCall();
        } finally {
            rawRequestConfigurer = previous;
        }
    }

    /** 按当前执行的回调构建请求，同时保留子类对 getRawCall() 的覆盖。 */
    public synchronized okhttp3.Call getRawCall(Callback<T> executionCallback) {
        if (executionCallback == null) return getRawCall();
        Callback<T> previous = callback;
        callback = executionCallback;
        try {
            return getRawCall();
        } finally {
            callback = previous;
        }
    }

    /** Rx支持，获取同步call对象 */
    public Call<T> adapt() {
        if (call == null) {
            return new CacheCall<>(this);
        } else {
            return call;
        }
    }

    /** Rx支持,获取同步call对象 */
    public <E> E adapt(CallAdapter<T, E> adapter) {
        Call<T> innerCall = call;
        if (innerCall == null) {
            innerCall = new CacheCall<>(this);
        }
        return adapter.adapt(innerCall, null);
    }

    /** Rx支持,获取同步call对象 */
    public <E> E adapt(AdapterParam param, CallAdapter<T, E> adapter) {
        Call<T> innerCall = call;
        if (innerCall == null) {
            innerCall = new CacheCall<>(this);
        }
        return adapter.adapt(innerCall, param);
    }

    /** 普通调用，阻塞方法，同步请求执行 */
    public Response execute() throws IOException {
        List<String> hosts = getLocalHosts();
        if (hosts.isEmpty()) return getRawCall().execute();
        final AtomicBoolean canceled = new AtomicBoolean();
        final AtomicReference<LocalHostFailover> active = new AtomicReference<>();
        LocalHostFailover.Pending pending = LocalHostFailover.registerPending(getEffectiveClient(), getTag(),
                new Runnable() {
                    @Override
                    public void run() {
                        canceled.set(true);
                        LocalHostFailover execution = active.get();
                        if (execution != null) execution.cancel();
                    }
                });
        LocalHostFailover failover = null;
        try {
            okhttp3.Call raw = getRawCall();
            failover = new LocalHostFailover(client, raw, hosts, retryCount);
            active.set(failover);
            if (canceled.get()) failover.cancel();
            pending.close();
            while (true) {
                try {
                    return raw.execute();
                } catch (IOException e) {
                    okhttp3.Call next = failover.next(raw, e);
                    if (next == null) throw e;
                    raw = next;
                }
            }
        } finally {
            pending.close();
            if (failover != null) failover.close();
        }
    }

    /** 非阻塞方法，异步请求，但是回调在子线程中执行 */
    public void execute(Callback<T> callback) {
        HttpUtils.checkNotNull(callback, "callback == null");

        Callback<?> callbackView = callback;
        if (callbackView instanceof FileCallback && ((FileCallback) callbackView).hasChecksum()) {
            if (getConverter(callback) != callback) {
                throw new IllegalStateException("checksum FileCallback cannot use a different converter");
            }
            if (cacheMode != CacheMode.NO_CACHE || cachePolicy != null || call != null) {
                throw new IllegalStateException("checksum FileCallback requires NO_CACHE and the default call and cache policy");
            }
        }

        setCallback(callback);
        Call<T> execution = call == null ? new CacheCall<>(this, callback) : call;
        execution.execute(callback);
    }
}
