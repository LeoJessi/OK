package top.jessi.okgo.exception;

import java.io.IOException;

/** 标记读取下载响应体时发生的 I/O 错误，保留原异常类型和原因。 */
public final class DownloadReadException extends IOException {
    private static final long serialVersionUID = 1L;

    private DownloadReadException() {
        super("error reading download response body");
    }

    /** 为响应体读取失败添加标记，并返回原异常。 */
    public static IOException mark(IOException error) {
        error.addSuppressed(new DownloadReadException());
        return error;
    }

    /** 判断异常是否由下载响应体的读取产生。 */
    public static boolean isReadFailure(Throwable error) {
        for (Throwable suppressed : error.getSuppressed()) {
            if (suppressed instanceof DownloadReadException) return true;
        }
        return false;
    }
}
