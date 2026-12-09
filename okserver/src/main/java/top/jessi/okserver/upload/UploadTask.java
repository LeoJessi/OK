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
package top.jessi.okserver.upload;

import android.content.ContentValues;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

import top.jessi.okgo.db.UploadManager;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.model.Response;
import top.jessi.okgo.request.base.ProgressRequestBody;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.OkLogger;
import top.jessi.okserver.OkUpload;
import top.jessi.okserver.task.PriorityRunnable;
import top.jessi.okgo.adapter.Call;

/**
 * 上传任务类
 */
public class UploadTask<T> implements Runnable {

    public Progress progress;
    public Map<Object, UploadListener<T>> listeners;
    private ThreadPoolExecutor executor;
    private PriorityRunnable priorityRunnable;
    private volatile Call<T> activeCall;
    private volatile boolean removed;
    private long generation;
    private final Object executionLock = new Object();

    public UploadTask(String tag, Request<T, ? extends Request> request) {
        HttpUtils.checkNotNull(tag, "tag == null");
        progress = new Progress();
        progress.tag = tag;
        progress.url = request.getBaseUrl();
        progress.status = Progress.NONE;
        progress.totalSize = -1;
        progress.request = request;

        executor = OkUpload.getInstance().getThreadPool().getExecutor();
        listeners = new HashMap<>();
    }

    public UploadTask(Progress progress) {
        HttpUtils.checkNotNull(progress, "progress == null");
        this.progress = progress;
        executor = OkUpload.getInstance().getThreadPool().getExecutor();
        listeners = new HashMap<>();
    }

    public UploadTask<T> priority(int priority) {
        progress.priority = priority;
        return this;
    }

    public UploadTask<T> extra1(Serializable extra1) {
        progress.extra1 = extra1;
        return this;
    }

    public UploadTask<T> extra2(Serializable extra2) {
        progress.extra2 = extra2;
        return this;
    }

    public UploadTask<T> extra3(Serializable extra3) {
        progress.extra3 = extra3;
        return this;
    }

    public UploadTask<T> save() {
        UploadManager.getInstance().replace(progress);
        return this;
    }

    public UploadTask<T> register(UploadListener<T> listener) {
        if (listener != null) {
            listeners.put(listener.tag, listener);
        }
        return this;
    }

    public void unRegister(UploadListener<T> listener) {
        HttpUtils.checkNotNull(listener, "listener == null");
        listeners.remove(listener.tag);
    }

    public void unRegister(String tag) {
        HttpUtils.checkNotNull(tag, "tag == null");
        listeners.remove(tag);
    }

    public synchronized UploadTask<T> start() {
        if (OkUpload.getInstance().getTask(progress.tag) == null || UploadManager.getInstance().get(progress.tag) == null) {
            throw new IllegalStateException("you must call UploadTask#save() before UploadTask#start()！");
        }
        if (progress.status != Progress.WAITING && progress.status != Progress.LOADING) {
            final long execution = ++generation;
            postOnStart(progress);
            postWaiting(progress);
            priorityRunnable = new PriorityRunnable(progress.priority, new Runnable() {
                @Override
                public void run() {
                    runExecution(execution);
                }
            });
            executor.execute(priorityRunnable);
        } else {
            OkLogger.w("the task with tag " + progress.tag + " is already in the upload queue, current task status is " + progress.status);
        }
        return this;
    }

    public synchronized void restart() {
        pause();
        progress.status = Progress.NONE;
        progress.currentSize = 0;
        progress.fraction = 0;
        progress.speed = 0;
        UploadManager.getInstance().replace(progress);
        start();
    }

    /** 暂停的方法 */
    public synchronized void pause() {
        executor.remove(priorityRunnable);
        if (progress.status == Progress.WAITING) {
            generation++;
            postPause(progress);
        } else if (progress.status == Progress.LOADING) {
            generation++;
            Call<T> call = activeCall;
            if (call != null) call.cancel();
            postPause(progress);
        } else {
            OkLogger.w("only the task with status WAITING(1) or LOADING(2) can pause, current status is " + progress.status);
        }
    }

    /** 删除一个任务,会删除下载文件 */
    public synchronized UploadTask<T> remove() {
        removed = true;
        pause();
        UploadManager.getInstance().delete(progress.tag);
        //noinspection unchecked
        UploadTask<T> task = (UploadTask<T>) OkUpload.getInstance().removeTask(progress.tag);
        postOnRemove(progress);
        return task;
    }

    @Override
    public void run() {
        long execution;
        synchronized (this) {
            execution = generation;
        }
        runExecution(execution);
    }

    private void runExecution(final long execution) {
        // 等待旧执行退出，避免两个 Call 竞争共享 Request 的上传拦截器。
        synchronized (executionLock) {
            final Call<T> call;
            synchronized (this) {
                if (removed || execution != generation || progress.status != Progress.WAITING) return;
                progress.status = Progress.LOADING;
                postLoading(progress);
                //noinspection unchecked
                Request<T, ? extends Request> request = (Request<T, ? extends Request>) progress.request;
                try {
                    call = request.adapt();
                } catch (Exception e) {
                    postOnError(progress, e);
                    return;
                }
                activeCall = call;
                request.uploadInterceptor(new ProgressRequestBody.UploadInterceptor() {
                    @Override
                    public void uploadProgress(Progress innerProgress) {
                        synchronized (UploadTask.this) {
                            if (removed || execution != generation || call.isCanceled()) return;
                            progress.from(innerProgress);
                            postLoading(progress);
                        }
                    }
                });
            }
            Response<T> response = null;
            Exception failure = null;
            try {
                response = call.execute();
            } catch (Exception e) {
                failure = e;
            } finally {
                synchronized (this) {
                    if (activeCall == call) activeCall = null;
                }
            }
            synchronized (this) {
                if (removed || execution != generation) return;
                if (failure != null) {
                    postOnError(progress, failure);
                } else if (response.isSuccessful()) {
                    postOnFinish(progress, response.body());
                } else {
                    postOnError(progress, response.getException());
                }
            }
        }
    }

    private void postForGeneration(final Runnable runnable) {
        final long postedGeneration;
        synchronized (this) {
            postedGeneration = generation;
        }
        HttpUtils.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                synchronized (UploadTask.this) {
                    if (removed || generation != postedGeneration) return;
                }
                runnable.run();
            }
        });
    }

    private void postOnStart(final Progress progress) {
        progress.speed = 0;
        progress.status = Progress.NONE;
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onStart(progress);
                }
            }
        });
    }

    private void postWaiting(final Progress progress) {
        progress.speed = 0;
        progress.status = Progress.WAITING;
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onProgress(progress);
                }
            }
        });
    }

    private void postPause(final Progress progress) {
        progress.speed = 0;
        progress.status = Progress.PAUSE;
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onProgress(progress);
                }
            }
        });
    }

    private void postLoading(final Progress progress) {
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onProgress(progress);
                }
            }
        });
    }

    private void postOnError(final Progress progress, final Throwable throwable) {
        progress.speed = 0;
        progress.status = Progress.ERROR;
        progress.exception = throwable;
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onProgress(progress);
                    listener.onError(progress);
                }
            }
        });
    }

    private void postOnFinish(final Progress progress, final T t) {
        progress.speed = 0;
        progress.fraction = 1.0f;
        progress.status = Progress.FINISH;
        updateDatabase(progress);
        postForGeneration(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onProgress(progress);
                    listener.onFinish(t, progress);
                }
            }
        });
    }

    private void postOnRemove(final Progress progress) {
        updateDatabase(progress);
        HttpUtils.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                for (UploadListener<T> listener : listeners.values()) {
                    listener.onRemove(progress);
                }
                listeners.clear();
            }
        });
    }

    private void updateDatabase(Progress progress) {
        ContentValues contentValues = Progress.buildUpdateContentValues(progress);
        UploadManager.getInstance().update(contentValues, progress.tag);
    }
}
