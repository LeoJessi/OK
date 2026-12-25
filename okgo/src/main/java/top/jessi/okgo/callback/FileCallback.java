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
import java.io.IOException;
import java.security.NoSuchAlgorithmException;

import top.jessi.okgo.convert.FileConvert;
import top.jessi.okgo.model.ChecksumAlgorithm;
import okhttp3.Call;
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

    /** 校验已有文件或下载结果的 MD5，摘要必须是 32 位十六进制字符串；格式错误通过请求失败报告。 */
    public FileCallback(String destFileDir, String destFileName, String md5) {
        this(destFileDir, destFileName, ChecksumAlgorithm.MD5, md5);
    }

    /**
     * 文件名明确时先校验已有文件，匹配则复用；否则下载后校验指定摘要。
     * 命中已有文件时，成功响应的 isFromCache() 为 true，原始 HTTP 响应为 null。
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

    /** 检查摘要参数，不访问文件或网络。 */
    public final void checkChecksumConfiguration() throws IOException {
        convert.checkChecksumConfiguration();
    }

    /** 在工作线程检查指定文件是否匹配摘要。 */
    public final File findVerifiedFile(Call call) throws IOException, NoSuchAlgorithmException {
        return convert.findVerifiedFile(call);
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
