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
package top.jessi.okserver;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.jessi.okgo.db.DownloadManager;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.request.base.Request;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.IOUtils;
import top.jessi.okgo.utils.OkLogger;
import top.jessi.okserver.download.DownloadTask;
import top.jessi.okserver.download.DownloadThreadPool;
import top.jessi.okserver.task.XExecutor;

/**
 * 全局的下载管理类
 *
 *     <service android:name="top.jessi.okserver.download.DownloadService"/>
 */
public class OkDownload {

    private String folder;                                      //下载的默认文件夹
    private DownloadThreadPool threadPool;                      //下载的线程池
    private ConcurrentHashMap<String, DownloadTask> taskMap;    //所有任务

    public static OkDownload getInstance() {
        return OkDownloadHolder.instance;
    }

    private static class OkDownloadHolder {
        private static final OkDownload instance = new OkDownload();
    }

    private OkDownload() {
        folder = HttpUtils.getDefaultDownloadDirectory().getAbsolutePath();
        IOUtils.createFolder(folder);
        threadPool = new DownloadThreadPool();
        taskMap = new ConcurrentHashMap<>();

        DownloadManager.getInstance().resetInterruptedTasks();
    }

    /**
     * 创建任务，或按 tag 找回内存及数据库中的已有任务。
     * 已有任务的 URL 不同时使用新请求；运行或排队中的任务须先停止或暂停。
     * URL 变更后须调用 save()：原目标和摘要一致时保留摘要断点，未配置摘要则从头下载。
     * URL 不变时，普通下载也可继续原断点；停止的任务会使用新请求配置，运行中的任务保留当前请求。
     */
    public static DownloadTask request(String tag, Request<File, ? extends Request> request) {
        ConcurrentHashMap<String, DownloadTask> taskMap = OkDownload.getInstance().taskMap;
        HttpUtils.checkNotNull(tag, "tag == null");
        HttpUtils.checkNotNull(request, "request == null");
        synchronized (taskMap) {
            DownloadTask task = taskMap.get(tag);
            if (task != null) {
                task.updateRequest(request);
                return task;
            }
            Progress saved = DownloadManager.getInstance().get(tag);
            if (saved == null) {
                task = new DownloadTask(tag, request);
            } else {
                if (saved.status == Progress.WAITING || saved.status == Progress.LOADING) {
                    saved.status = Progress.NONE;
                    saved.speed = 0;
                }
                task = new DownloadTask(saved);
                task.updateRequest(request);
            }
            taskMap.put(tag, task);
            return task;
        }
    }

    /** 从数据库中恢复任务 */
    public static DownloadTask restore(Progress progress) {
        ConcurrentHashMap<String, DownloadTask> taskMap = OkDownload.getInstance().taskMap;
        synchronized (taskMap) {
            DownloadTask task = taskMap.get(progress.tag);
            if (task != null) return task;
            // progress 可能在管理器初始化、数据库状态重置之前就已读取。
            if (progress.status == Progress.WAITING || progress.status == Progress.LOADING) {
                progress.status = Progress.NONE;
                progress.speed = 0;
            }
            DownloadTask created = new DownloadTask(progress);
            DownloadTask existing = taskMap.putIfAbsent(progress.tag, created);
            return existing == null ? created : existing;
        }
    }

    /** 从数据库中恢复任务 */
    public static List<DownloadTask> restore(List<Progress> progressList) {
        List<DownloadTask> tasks = new ArrayList<>();
        for (Progress progress : progressList) {
            tasks.add(restore(progress));
        }
        return tasks;
    }

    /** 开始所有任务 */
    public void startAll() {
        for (Map.Entry<String, DownloadTask> entry : taskMap.entrySet()) {
            DownloadTask task = entry.getValue();
            if (task == null) {
                OkLogger.w("can't find task with tag = " + entry.getKey());
                continue;
            }
            task.start();
        }
    }

    /** 暂停全部任务 */
    public void pauseAll() {
        //先停止未开始的任务
        for (Map.Entry<String, DownloadTask> entry : taskMap.entrySet()) {
            DownloadTask task = entry.getValue();
            if (task == null) {
                OkLogger.w("can't find task with tag = " + entry.getKey());
                continue;
            }
            if (task.progress.status != Progress.LOADING) {
                task.pause();
            }
        }
        //再停止进行中的任务
        for (Map.Entry<String, DownloadTask> entry : taskMap.entrySet()) {
            DownloadTask task = entry.getValue();
            if (task == null) {
                OkLogger.w("can't find task with tag = " + entry.getKey());
                continue;
            }
            if (task.progress.status == Progress.LOADING) {
                task.pause();
            }
        }
    }

    /** 删除所有任务 */
    public void removeAll() {
        removeAll(false);
    }

    /**
     * 删除所有任务
     *
     * @param isDeleteFile 删除任务是否删除文件
     */
    public void removeAll(boolean isDeleteFile) {
        Map<String, DownloadTask> map = new HashMap<>(taskMap);
        //先删除未开始的任务
        for (Map.Entry<String, DownloadTask> entry : map.entrySet()) {
            DownloadTask task = entry.getValue();
            if (task == null) {
                OkLogger.w("can't find task with tag = " + entry.getKey());
                continue;
            }
            if (task.progress.status != Progress.LOADING) {
                task.remove(isDeleteFile);
            }
        }
        //再删除进行中的任务
        for (Map.Entry<String, DownloadTask> entry : map.entrySet()) {
            DownloadTask task = entry.getValue();
            if (task == null) {
                OkLogger.w("can't find task with tag = " + entry.getKey());
                continue;
            }
            if (task.progress.status == Progress.LOADING) {
                task.remove(isDeleteFile);
            }
        }
    }

    /** 设置下载目录 */
    public String getFolder() {
        return folder;
    }

    public OkDownload setFolder(String folder) {
        this.folder = folder;
        return this;
    }

    public DownloadThreadPool getThreadPool() {
        return threadPool;
    }

    public Map<String, DownloadTask> getTaskMap() {
        return Collections.unmodifiableMap(taskMap);
    }

    public DownloadTask getTask(String tag) {
        return taskMap.get(tag);
    }

    public boolean hasTask(String tag) {
        return taskMap.containsKey(tag);
    }

    public DownloadTask removeTask(String tag) {
        DownloadTask task = taskMap.get(tag);
        if (task == null) return null;
        synchronized (task) {
            if (taskMap.get(tag) != task) return null;
            task.pause();
            taskMap.remove(tag, task);
            return task;
        }
    }

    public void addOnAllTaskEndListener(XExecutor.OnAllTaskEndListener listener) {
        threadPool.getExecutor().addOnAllTaskEndListener(listener);
    }

    public void removeOnAllTaskEndListener(XExecutor.OnAllTaskEndListener listener) {
        threadPool.getExecutor().removeOnAllTaskEndListener(listener);
    }
}
