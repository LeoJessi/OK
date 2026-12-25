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

import java.io.File;
import java.io.IOException;

import top.jessi.okgo.cache.CacheEntity;
import top.jessi.okgo.cache.CacheMode;
import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.callback.FileCallback;
import top.jessi.okgo.convert.Converter;
import top.jessi.okgo.model.Response;
import top.jessi.okgo.request.base.Request;

public class NoCachePolicy<T> extends BaseCachePolicy<T> {

    public NoCachePolicy(Request<T, ? extends Request> request) {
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
        return requestNetworkSync();
    }

    @Override
    public void requestAsync(CacheEntity<T> cacheEntity, Callback<T> callback) {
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
                Callback<?> callbackView = callback;
                if (callbackView instanceof FileCallback && ((FileCallback) callbackView).hasChecksum()) {
                    try {
                        ((FileCallback) callbackView).checkChecksumConfiguration();
                    } catch (IOException failure) {
                        onError(Response.error(false, rawCall, null, failure));
                        return;
                    }
                }
                if (callbackView instanceof FileCallback && ((FileCallback) callbackView).hasChecksum()
                        && callbackView == rawCall.request().tag(FileCallback.class)) {
                    checkExistingFile((FileCallback) callbackView);
                    return;
                }
                requestNetworkAsync();
            }
        });
    }

    private void checkExistingFile(FileCallback fileCallback) {
        beginDownloadExecution();
        if (isCanceled()) return;
        try {
            request.getEffectiveClient().dispatcher().executorService().execute(() -> {
                try {
                    Converter<?> converter = request.getConverter(mCallback);
                    if (request.getCacheMode() != CacheMode.NO_CACHE || request.getCachePolicy() != null
                            || converter != fileCallback) {
                        throw new IllegalStateException("checksum FileCallback requires NO_CACHE and its own converter");
                    }
                    File file = fileCallback.findVerifiedFile(rawCall);
                    if (isCanceled()) return;
                    if (file == null) {
                        requestNetworkAsync();
                        return;
                    }
                    deliverExistingFile(file);
                } catch (Throwable failure) {
                    if (!isCanceled()) deliverLocalFailure(failure);
                }
            });
        } catch (RuntimeException failure) {
            if (!isCanceled()) deliverLocalFailure(failure);
        }
    }

    @SuppressWarnings("unchecked")
    private void deliverExistingFile(File file) {
        Response<T> response = Response.success(true, (T) file, rawCall, null);
        runOnUiThread(() -> {
            try {
                if (isCanceled()) return;
                mCallback.onSuccess(response);
                if (!isCanceled()) mCallback.onFinish();
            } finally {
                finishAsyncExecution();
            }
        });
    }

    private void deliverLocalFailure(Throwable failure) {
        beginDownloadExecution();
        Response<T> response = Response.error(false, rawCall, null, failure);
        runOnUiThread(() -> {
            try {
                if (isCanceled()) return;
                mCallback.onFailure(response);
                if (!isCanceled()) mCallback.onFinish();
            } finally {
                finishAsyncExecution();
            }
        });
    }
}
