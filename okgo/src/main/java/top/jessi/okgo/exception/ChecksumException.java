package top.jessi.okgo.exception;

import java.io.IOException;

import top.jessi.okgo.model.ChecksumAlgorithm;

/** 下载文件的摘要与期望值不一致。 */
public class ChecksumException extends IOException {
    private static final long serialVersionUID = 1L;

    private final ChecksumAlgorithm algorithm;
    private final String expected;
    private final String actual;

    public ChecksumException(ChecksumAlgorithm algorithm, String expected, String actual) {
        super(algorithm + " checksum mismatch: expected " + expected + ", actual " + actual);
        this.algorithm = algorithm;
        this.expected = expected;
        this.actual = actual;
    }

    public ChecksumAlgorithm getAlgorithm() {
        return algorithm;
    }

    public String getExpected() {
        return expected;
    }

    public String getActual() {
        return actual;
    }
}
