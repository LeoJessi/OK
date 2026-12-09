package top.jessi.okgo.model;

/** 下载文件支持的摘要算法。摘要值使用十六进制字符串表示。 */
public enum ChecksumAlgorithm {
    MD5("MD5", 32),
    SHA_256("SHA-256", 64);

    private final String digestName;
    private final int hexLength;

    ChecksumAlgorithm(String digestName, int hexLength) {
        this.digestName = digestName;
        this.hexLength = hexLength;
    }

    public String getDigestName() {
        return digestName;
    }

    public int getHexLength() {
        return hexLength;
    }
}
