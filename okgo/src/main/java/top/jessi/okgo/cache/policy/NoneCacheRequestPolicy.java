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

import androidx.annotation.NonNull;
import java.io.IOException;

import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.model.Response;
import top.jessi.okgo.request.base.Request;

public class NoneCacheRequestPolicy<T> extends BaseCachePolicy<T> {

    public NoneCacheRequestPolicy(Request<T, ? extends Request> request) {
        super(request);
    }

    @Override
    public void onSuccess(@NonNull final Response<T> success) {
        runCallbackOnUiThread(new Runnable() {
            @Override
            public void run() {
                mCallback.onSuccess(success);
                if (!isCanceled()) mCallback.onFinish();
            }
        });
    }

    @Override
    public void onError(final Response<T> error) {
        runCallbackOnUiThread(new Runnable() {
            @Override
            public void run() {
                mCallback.onFailure(error);
                if (!isCanceled()) mCallback.onFinish();
            }
        });
    }

    @Override
    public Response<T> requestSync(CacheEntity<T> cacheEntity) {
        try {
            prepareRawCall();
        } catch (Throwable throwable) {
            return Response.error(false, rawCall, null, throwable);
        }
        if (isCanceled()) return Response.error(false, rawCall, null, new IOException("Canceled"));
        Response<T> response = null;
        if (cacheEntity != null) {
            response = Response.success(true, cacheEntity.getData(), rawCall, null);
        }
        if (response == null) {
            response = requestNetworkSync();
        }
        return response;
    }

    @Override
    public void requestAsync(final CacheEntity<T> cacheEntity, Callback<T> callback) {
        mCallback = callback;
        runRequestOnUiThread(new Runnable() {
            @Override
            public void run() {
                mCallback.onStart(request);
                if (isCanceled()) return;

                try {
                    prepareRawCall();
                } catch (Throwable throwable) {
                    if (isCanceled()) return;
                    Response<T> error = Response.error(false, rawCall, null, throwable);
                    mCallback.onFailure(error);
                    return;
                }
                if (isCanceled()) return;
                if (cacheEntity != null) {
                    Response<T> success = Response.success(true, cacheEntity.getData(), rawCall, null);
                    mCallback.onCacheSuccess(success);
                    if (!isCanceled()) mCallback.onFinish();
                    return;
                }
                requestNetworkAsync();
            }
        });
    }
}
