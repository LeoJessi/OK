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
package top.jessi.okgo.db;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteException;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

import top.jessi.okgo.model.Progress;
import top.jessi.okgo.utils.OkLogger;

public class DownloadManager extends BaseDao<Progress> {

    static final String CHECKSUM_ALGORITHM = "checksumAlgorithm";
    static final String EXPECTED_CHECKSUM = "expectedChecksum";
    static final String PART_PATH = "partPath";
    static final String PART_ETAG = "partETag";
    static final String FORCE_DOWNLOAD = "forceDownload";

    @Override
    protected String[] getQueryColumns(String[] columns) {
        if (columns == null || columns.length == 0) return columns;
        // 老调用方可能显式选择 v1 的全部列，恢复任务时仍需读取真实的校验配置。
        LinkedHashSet<String> projection = new LinkedHashSet<>(Arrays.asList(columns));
        projection.addAll(Arrays.asList(CHECKSUM_ALGORITHM, EXPECTED_CHECKSUM, PART_PATH, PART_ETAG, FORCE_DOWNLOAD));
        return projection.toArray(new String[0]);
    }

    private DownloadManager() {
        super(new DBHelper());
    }

    public static DownloadManager getInstance() {
        return DownloadManagerHolder.instance;
    }

    private static class DownloadManagerHolder {
        private static final DownloadManager instance = new DownloadManager();
    }

    @Override
    public Progress parseCursorToBean(Cursor cursor) {
        Progress progress = Progress.parseCursorToBean(cursor);
        progress.checksumAlgorithm = optionalString(cursor, CHECKSUM_ALGORITHM);
        progress.expectedChecksum = optionalString(cursor, EXPECTED_CHECKSUM);
        progress.downloadPartPath = optionalString(cursor, PART_PATH);
        progress.downloadETag = optionalString(cursor, PART_ETAG);
        int forceIndex = cursor.getColumnIndex(FORCE_DOWNLOAD);
        progress.forceDownload = forceIndex >= 0 && cursor.getInt(forceIndex) != 0;
        return progress;
    }

    private static String optionalString(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column);
        return index < 0 ? null : cursor.getString(index);
    }

    @Override
    public ContentValues getContentValues(Progress progress) {
        ContentValues values = Progress.buildContentValues(progress);
        putChecksumValues(values, progress);
        return values;
    }

    public boolean updateVerifiedDownload(Progress progress) {
        ContentValues values = Progress.buildUpdateContentValues(progress);
        values.put(Progress.FILE_NAME, progress.fileName);
        values.put(Progress.FILE_PATH, progress.filePath);
        putChecksumValues(values, progress);
        lock.lock();
        try {
            return database.update(getTableName(), values, Progress.TAG + "=?", new String[]{progress.tag}) == 1;
        } catch (SQLiteException error) {
            OkLogger.printStackTrace(error);
            return false;
        } finally {
            lock.unlock();
        }
    }

    public boolean saveDownload(Progress progress) {
        ContentValues values = getContentValues(progress);
        lock.lock();
        try {
            return database.replaceOrThrow(getTableName(), null, values) != -1;
        } catch (SQLiteException error) {
            OkLogger.printStackTrace(error);
            return false;
        } finally {
            lock.unlock();
        }
    }

    public void resetInterruptedTasks() {
        ContentValues values = new ContentValues();
        values.put(Progress.STATUS, Progress.NONE);
        update(values, Progress.STATUS + " IN (?, ?, ?)", new String[]{
                String.valueOf(Progress.WAITING), String.valueOf(Progress.LOADING), String.valueOf(Progress.PAUSE)});
    }

    private static void putChecksumValues(ContentValues values, Progress progress) {
        values.put(CHECKSUM_ALGORITHM, progress.checksumAlgorithm);
        values.put(EXPECTED_CHECKSUM, progress.expectedChecksum);
        values.put(PART_PATH, progress.downloadPartPath);
        values.put(PART_ETAG, progress.downloadETag);
        values.put(FORCE_DOWNLOAD, progress.forceDownload ? 1 : 0);
    }

    @Override
    public String getTableName() {
        return DBHelper.TABLE_DOWNLOAD;
    }

    @Override
    public void unInit() {
    }

    /** 获取下载任务 */
    public Progress get(String tag) {
        return queryOne(Progress.TAG + "=?", new String[]{tag});
    }

    /** 移除下载任务 */
    public void delete(String taskKey) {
        delete(Progress.TAG + "=?", new String[]{taskKey});
    }

    /** 更新下载任务 */
    public boolean update(Progress progress) {
        return update(progress, Progress.TAG + "=?", new String[]{progress.tag});
    }

    /** 更新下载任务 */
    public boolean update(ContentValues contentValues, String tag) {
        return update(contentValues, Progress.TAG + "=?", new String[]{tag});
    }

    /** 获取所有下载信息 */
    public List<Progress> getAll() {
        return query(null, null, null, null, null, Progress.DATE + " ASC", null);
    }

    /** 获取所有下载信息 */
    public List<Progress> getFinished() {
        return query(null, "status=?", new String[]{Progress.FINISH + ""}, null, null, Progress.DATE + " ASC", null);
    }

    /** 获取所有下载信息 */
    public List<Progress> getDownloading() {
        return query(null, "status not in(?)", new String[]{Progress.FINISH + ""}, null, null, Progress.DATE + " ASC", null);
    }

    /** 清空下载任务 */
    public boolean clear() {
        return deleteAll();
    }
}
