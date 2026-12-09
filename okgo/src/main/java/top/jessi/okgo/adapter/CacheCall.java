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
package top.jessi.okgo.adapter;

import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.cache.policy.CachePolicy;
import top.jessi.okgo.cache.policy.BaseCachePolicy;
import top.jessi.okgo.cache.policy.DefaultCachePolicy;
import top.jessi.okgo.cache.policy.FirstCacheRequestPolicy;
import top.jessi.okgo.cache.policy.NoCachePolicy;
import top.jessi.okgo.cache.policy.NoneCacheRequestPolicy;
import top.jessi.okgo.cache.policy.RequestFailedCachePolicy;
import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.model.Response;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.utils.HttpUtils;

/**
 * 带缓存的请求
 */
public class CacheCall<T> implements Call<T> {

    private CachePolicy<T> policy = null;
    private Request<T, ? extends Request> request;
    private final Callback<T> executionCallback;

    public CacheCall(Request<T, ? extends Request> request) {
        this(request, null);
    }

    public CacheCall(Request<T, ? extends Request> request, Callback<T> executionCallback) {
        this.request = request;
        this.executionCallback = executionCallback;
        this.policy = preparePolicy();
        BaseCachePolicy<T> builtIn = builtInPolicy();
        if (builtIn != null) builtIn.setExecutionCallback(executionCallback);
    }

    @Override
    public Response<T> execute() {
        BaseCachePolicy<T> builtIn = builtInPolicy();
        if (builtIn != null) builtIn.beginLocalExecution();
        try {
            CacheEntity<T> cacheEntity = policy.prepareCache();
            return policy.requestSync(cacheEntity);
        } finally {
            if (builtIn != null) builtIn.finishLocalPreparation();
        }
    }

    @Override
    public void execute(Callback<T> callback) {
        HttpUtils.checkNotNull(callback, "callback == null");

        BaseCachePolicy<T> builtIn = builtInPolicy();
        if (builtIn != null) builtIn.beginLocalExecution();
        try {
            CacheEntity<T> cacheEntity = policy.prepareCache();
            policy.requestAsync(cacheEntity, callback);
        } catch (RuntimeException | Error failure) {
            if (builtIn != null) builtIn.finishLocalPreparation();
            throw failure;
        }
    }

    @SuppressWarnings("unchecked")
    private BaseCachePolicy<T> builtInPolicy() {
        return request.getCachePolicy() == null && policy instanceof BaseCachePolicy
                ? (BaseCachePolicy<T>) policy : null;
    }

    private CachePolicy<T> preparePolicy() {
        switch (request.getCacheMode()) {
            case DEFAULT:
                policy = new DefaultCachePolicy<>(request);
                break;
            case NO_CACHE:
                policy = new NoCachePolicy<>(request);
                break;
            case IF_NONE_CACHE_REQUEST:
                policy = new NoneCacheRequestPolicy<>(request);
                break;
            case FIRST_CACHE_THEN_REQUEST:
                policy = new FirstCacheRequestPolicy<>(request);
                break;
            case REQUEST_FAILED_READ_CACHE:
                policy = new RequestFailedCachePolicy<>(request);
                break;
        }
        if (request.getCachePolicy() != null) {
            policy = request.getCachePolicy();
        }
        HttpUtils.checkNotNull(policy, "policy == null");
        return policy;
    }

    @Override
    public boolean isExecuted() {
        return policy.isExecuted();
    }

    @Override
    public void cancel() {
        policy.cancel();
    }

    @Override
    public boolean isCanceled() {
        return policy.isCanceled();
    }

    @SuppressWarnings("CloneDoesntCallSuperClone")
    @Override
    public Call<T> clone() {
        return new CacheCall<>(request, executionCallback);
    }

    public Request getRequest() {
        return request;
    }
}
