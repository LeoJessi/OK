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
package top.jessi.okgo.callback;

import java.io.File;

import top.jessi.okgo.convert.FileConvert;
import top.jessi.okgo.model.ChecksumAlgorithm;
import okhttp3.Response;

/**
 * 文件的回调下载进度监听
 */
public abstract class FileCallback extends AbsCallback<File> {

    private FileConvert convert;    //文件转换类

    public FileCallback() {
        this(null);
    }

    public FileCallback(String destFileName) {
        this(null, destFileName);
    }

    public FileCallback(String destFileDir, String destFileName) {
        convert = new FileConvert(destFileDir, destFileName);
        convert.setCallback(this);
    }

    /** 下载完成后校验 MD5，摘要必须是 32 位十六进制字符串。 */
    public FileCallback(String destFileDir, String destFileName, String md5) {
        this(destFileDir, destFileName, ChecksumAlgorithm.MD5, md5);
    }

    /**
     * 下载完成后校验指定摘要；校验失败时不会覆盖已有目标文件。
     * 使用 Request.execute(callback) 时，须使用 NO_CACHE、默认 Call 和缓存策略，
     * 且不能另设转换器，以确保文件转换过程不会被绕过。
     */
    public FileCallback(String destFileDir, String destFileName,
                        ChecksumAlgorithm algorithm, String expectedChecksum) {
        convert = new FileConvert(destFileDir, destFileName, algorithm, expectedChecksum);
        convert.setCallback(this);
    }

    /** 是否启用了下载文件摘要校验。 */
    public final boolean hasChecksum() {
        return convert.hasChecksum();
    }

    @Override
    public File convertResponse(Response response) throws Throwable {
        try {
            return convert.convertResponse(response);
        } finally {
            response.close();
        }
    }
}
