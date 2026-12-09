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
package top.jessi.okgo.convert;

import android.os.Environment;
import android.text.TextUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;

import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.exception.ChecksumException;
import top.jessi.okgo.model.ChecksumAlgorithm;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.IOUtils;
import top.jessi.okgo.utils.OkLogger;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 字符串的转换器
 */
public class FileConvert implements Converter<File> {

    public static final String DM_TARGET_FOLDER = File.separator + "download" + File.separator; //下载目标文件夹

    private String folder;                  //目标文件存储的文件夹路径
    private String fileName;                //目标文件存储的文件名
    private Callback<File> callback;        //下载回调
    private final ChecksumAlgorithm checksumAlgorithm;
    private final String expectedChecksum;

    public FileConvert() {
        this(null);
    }

    public FileConvert(String fileName) {
        this(Environment.getExternalStorageDirectory() + DM_TARGET_FOLDER, fileName);
    }

    public FileConvert(String folder, String fileName) {
        this.folder = folder;
        this.fileName = fileName;
        this.checksumAlgorithm = null;
        this.expectedChecksum = null;
    }

    public FileConvert(String folder, String fileName, ChecksumAlgorithm algorithm, String expectedChecksum) {
        if (algorithm == null) throw new IllegalArgumentException("checksum algorithm == null");
        if (expectedChecksum == null || expectedChecksum.length() != algorithm.getHexLength()
                || !expectedChecksum.matches("[0-9a-fA-F]+")) {
            throw new IllegalArgumentException("invalid " + algorithm + " checksum");
        }
        this.folder = folder;
        this.fileName = fileName;
        this.checksumAlgorithm = algorithm;
        this.expectedChecksum = expectedChecksum;
    }

    public boolean hasChecksum() {
        return checksumAlgorithm != null;
    }

    public void setCallback(Callback<File> callback) {
        this.callback = callback;
    }

    @Override
    public File convertResponse(Response response) throws Throwable {
        if (hasChecksum()) return convertWithChecksum(response);
        String url = response.request().url().toString();
        if (TextUtils.isEmpty(folder)) folder = Environment.getExternalStorageDirectory() + DM_TARGET_FOLDER;
        if (TextUtils.isEmpty(fileName)) fileName = HttpUtils.getNetFileName(response, url);

        File dir = new File(folder);
        IOUtils.createFolder(dir);
        File file = new File(dir, fileName);
        IOUtils.delFileOrFolder(file);

        InputStream bodyStream = null;
        byte[] buffer = new byte[8192];
        FileOutputStream fileOutputStream = null;
        try {
            ResponseBody body = response.body();
            if (body == null) return null;

            bodyStream = body.byteStream();
            Progress progress = new Progress();
            progress.totalSize = body.contentLength();
            progress.fileName = fileName;
            progress.filePath = file.getAbsolutePath();
            progress.status = Progress.LOADING;
            progress.url = url;
            progress.tag = url;

            int len;
            fileOutputStream = new FileOutputStream(file);
            while ((len = bodyStream.read(buffer)) != -1) {
                fileOutputStream.write(buffer, 0, len);

                if (callback == null) continue;
                Progress.changeProgress(progress, len, new Progress.Action() {
                    @Override
                    public void call(Progress progress) {
                        onProgress(progress);
                    }
                });
            }
            fileOutputStream.flush();
            return file;
        } finally {
            IOUtils.closeQuietly(bodyStream);
            IOUtils.closeQuietly(fileOutputStream);
        }
    }

    private File convertWithChecksum(Response response) throws Exception {
        if (!response.isSuccessful()) throw new IOException("download failed: HTTP " + response.code());
        ResponseBody body = response.body();
        if (body == null) throw new IOException("download response body is null");

        String url = response.request().url().toString();
        if (TextUtils.isEmpty(folder)) folder = Environment.getExternalStorageDirectory() + DM_TARGET_FOLDER;
        if (TextUtils.isEmpty(fileName)) fileName = HttpUtils.getNetFileName(response, url);
        File target = new File(folder, fileName).getAbsoluteFile();
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())) {
            throw new IOException("cannot create download directory: " + parent);
        }

        // 每次请求使用独立临时文件，失败时保留原目标文件。
        File temporary = File.createTempFile("okgo-download-", ".part", parent);
        try {
            Progress progress = new Progress();
            progress.totalSize = body.contentLength();
            progress.fileName = fileName;
            progress.filePath = target.getAbsolutePath();
            progress.status = Progress.LOADING;
            progress.url = url;
            progress.tag = url;
            byte[] buffer = new byte[8192];
            try (InputStream input = body.byteStream(); FileOutputStream output = new FileOutputStream(temporary)) {
                int length;
                while ((length = input.read(buffer)) != -1) {
                    output.write(buffer, 0, length);
                    if (callback != null) {
                        Progress.changeProgress(progress, length, new Progress.Action() {
                            @Override
                            public void call(Progress progress) {
                                onProgress(progress);
                            }
                        });
                    }
                }
                output.flush();
            }

            MessageDigest digest = MessageDigest.getInstance(checksumAlgorithm.getDigestName());
            try (InputStream input = new FileInputStream(temporary)) {
                int length;
                while ((length = input.read(buffer)) != -1) digest.update(buffer, 0, length);
            }
            StringBuilder actual = new StringBuilder(checksumAlgorithm.getHexLength());
            for (byte value : digest.digest()) {
                int unsigned = value & 0xff;
                actual.append(Character.forDigit(unsigned >>> 4, 16));
                actual.append(Character.forDigit(unsigned & 0xf, 16));
            }
            if (!expectedChecksum.equalsIgnoreCase(actual.toString())) {
                throw new ChecksumException(checksumAlgorithm, expectedChecksum, actual.toString());
            }
            if (!temporary.renameTo(target)) throw new IOException("cannot replace download file: " + target);
            return target;
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                OkLogger.w("cannot delete temporary download file: " + temporary);
            }
        }
    }

    private void onProgress(final Progress progress) {
        HttpUtils.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                callback.downloadProgress(progress);   //进度回调的方法
            }
        });
    }
}
