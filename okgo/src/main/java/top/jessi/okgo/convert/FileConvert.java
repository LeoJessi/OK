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
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.TextUtils;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import top.jessi.okgo.callback.Callback;
import top.jessi.okgo.exception.ChecksumException;
import top.jessi.okgo.exception.DownloadReadException;
import top.jessi.okgo.model.ChecksumAlgorithm;
import top.jessi.okgo.model.Progress;
import top.jessi.okgo.utils.HttpUtils;
import top.jessi.okgo.utils.OkLogger;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.Call;

/**
 * 将响应体转换为下载文件。
 */
public class FileConvert implements Converter<File> {

    public static final String DM_TARGET_FOLDER = File.separator + "download" + File.separator; //下载目标文件夹

    private final String folder;            //目标文件存储的文件夹路径
    private final String fileName;          //目标文件存储的文件名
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

    /** 目标文件名明确时，在工作线程中校验已有文件。 */
    public File findVerifiedFile(Call call) throws IOException, NoSuchAlgorithmException {
        if (!hasChecksum() || TextUtils.isEmpty(fileName)) return null;
        String targetFolder = TextUtils.isEmpty(folder)
                ? Environment.getExternalStorageDirectory() + DM_TARGET_FOLDER : folder;
        File target = new File(targetFolder, fileName).getAbsoluteFile();
        if (!target.isFile()) return null;
        StructStat before = statFile(target);
        if (before == null) return null;
        long modified = target.lastModified();
        try {
            verifyChecksum(target, new byte[8192], call);
        } catch (ChecksumException mismatch) {
            return null;
        } catch (FileNotFoundException missing) {
            if (!target.exists()) return null;
            throw missing;
        }
        StructStat after = statFile(target);
        if (after == null || before.st_dev != after.st_dev || before.st_ino != after.st_ino
                || before.st_size != after.st_size || before.st_mtime != after.st_mtime
                || before.st_ctime != after.st_ctime || target.lastModified() != modified) return null;
        return target;
    }

    private static StructStat statFile(File file) throws IOException {
        try {
            return Os.stat(file.getAbsolutePath());
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.ENOENT) return null;
            throw new IOException("cannot inspect existing download file: " + file, error);
        }
    }

    @Override
    public File convertResponse(Response response) throws Throwable {
        boolean verify = hasChecksum();
        if (verify && !response.isSuccessful()) {
            throw new IOException("download failed: HTTP " + response.code());
        }
        ResponseBody body = response.body();
        if (body == null) {
            if (verify) throw new IOException("download response body is null");
            return null;
        }

        String url = response.request().url().toString();
        String targetFolder = TextUtils.isEmpty(folder)
                ? Environment.getExternalStorageDirectory() + DM_TARGET_FOLDER : folder;
        String targetName = TextUtils.isEmpty(fileName) ? HttpUtils.getNetFileName(response, url) : fileName;
        File directory = new File(targetFolder);
        File target = new File(directory, targetName);
        File absoluteTarget = target.getAbsoluteFile();
        File parent = absoluteTarget.getParentFile();
        File directoryToCreate = verify ? parent : directory;
        if (parent == null || (!directoryToCreate.isDirectory()
                && !directoryToCreate.mkdirs() && !directoryToCreate.isDirectory())) {
            throw new IOException("cannot create download directory: " + directoryToCreate);
        }

        // 每次尝试使用独立的临时文件，下载失败时保留原目标文件。
        File temporary = File.createTempFile("okgo-download-", ".part", parent);
        try {
            long contentLength = body.contentLength();
            Progress progress = new Progress();
            progress.totalSize = contentLength;
            progress.fileName = targetName;
            progress.filePath = target.getAbsolutePath();
            progress.status = Progress.LOADING;
            progress.url = url;
            progress.tag = url;
            byte[] buffer = new byte[8192];
            try (InputStream input = body.byteStream(); FileOutputStream output = new FileOutputStream(temporary)) {
                long bytesRead = 0;
                int length;
                while ((length = readBody(input, buffer)) != -1) {
                    output.write(buffer, 0, length);
                    bytesRead += length;
                    if (callback != null) {
                        Progress.changeProgress(progress, length, new Progress.Action() {
                            @Override
                            public void call(Progress progress) {
                                onProgress(progress);
                            }
                        });
                    }
                }
                if (contentLength >= 0 && bytesRead < contentLength) {
                    throw DownloadReadException.mark(new EOFException(
                            "download expected " + contentLength + " bytes but received " + bytesRead));
                }
                output.flush();
            }

            if (verify) verifyChecksum(temporary, buffer, null);
            if (!temporary.renameTo(absoluteTarget)) throw new IOException("cannot replace download file: " + absoluteTarget);
            return verify ? absoluteTarget : target;
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                OkLogger.w("cannot delete temporary download file: " + temporary);
            }
        }
    }

    private static int readBody(InputStream input, byte[] buffer) throws IOException {
        try {
            return input.read(buffer);
        } catch (IOException e) {
            throw DownloadReadException.mark(e);
        }
    }

    private void verifyChecksum(File file, byte[] buffer, Call call) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance(checksumAlgorithm.getDigestName());
        try (InputStream input = new FileInputStream(file)) {
            int length;
            while ((length = input.read(buffer)) != -1) {
                if (call != null && call.isCanceled()) throw new IOException("download canceled");
                digest.update(buffer, 0, length);
            }
        }
        StringBuilder actual = new StringBuilder(checksumAlgorithm.getHexLength());
        for (byte value : digest.digest()) {
            int unsigned = value & 0xff;
            actual.append(Character.forDigit(unsigned >>> 4, 16));
            actual.append(Character.forDigit(unsigned & 0xf, 16));
        }
        String actualChecksum = actual.toString();
        if (!expectedChecksum.equalsIgnoreCase(actualChecksum)) {
            throw new ChecksumException(checksumAlgorithm, expectedChecksum, actualChecksum);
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
