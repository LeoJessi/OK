package top.jessi.okgo.utils;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import top.jessi.okgo.exception.ChecksumException;
import top.jessi.okgo.model.ChecksumAlgorithm;

public final class FileChecksum {

    public interface Cancellation {
        boolean isCanceled();
    }

    private final ChecksumAlgorithm algorithm;
    private final String expected;

    public FileChecksum(ChecksumAlgorithm algorithm, String expected) {
        if (algorithm == null) throw new IllegalArgumentException("checksum algorithm == null");
        if (expected == null || expected.length() != algorithm.getHexLength() || !expected.matches("[0-9a-fA-F]+")) {
            throw new IllegalArgumentException("invalid " + algorithm + " checksum");
        }
        this.algorithm = algorithm;
        this.expected = expected;
    }

    /** 返回通过校验的文件长度；路径不存在、不是普通文件或在校验期间变化时返回 -1。 */
    public long verifyStable(File file, Cancellation cancellation) throws IOException {
        StructStat before = stat(file);
        if (before == null || !OsConstants.S_ISREG(before.st_mode)) return -1;
        long modified = file.lastModified();
        try {
            verify(file, new byte[8192], cancellation);
        } catch (FileNotFoundException missing) {
            if (stat(file) == null) return -1;
            throw missing;
        }
        StructStat after = stat(file);
        if (after == null || before.st_dev != after.st_dev || before.st_ino != after.st_ino
                || before.st_size != after.st_size || before.st_mtime != after.st_mtime
                || before.st_ctime != after.st_ctime || file.lastModified() != modified) return -1;
        return after.st_size;
    }

    public void verify(File file, byte[] buffer, Cancellation cancellation) throws IOException {
        if (buffer == null || buffer.length == 0) throw new IllegalArgumentException("checksum buffer must not be empty");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(algorithm.getDigestName());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("unsupported checksum algorithm: " + algorithm, unavailable);
        }
        try (InputStream input = new FileInputStream(file)) {
            while (true) {
                if (cancellation != null && cancellation.isCanceled()) throw new InterruptedIOException("download canceled");
                int length = input.read(buffer);
                if (length == -1) break;
                digest.update(buffer, 0, length);
            }
        }
        if (cancellation != null && cancellation.isCanceled()) throw new InterruptedIOException("download canceled");
        StringBuilder actual = new StringBuilder(algorithm.getHexLength());
        for (byte value : digest.digest()) {
            int unsigned = value & 0xff;
            actual.append(Character.forDigit(unsigned >>> 4, 16));
            actual.append(Character.forDigit(unsigned & 0xf, 16));
        }
        String actualChecksum = actual.toString();
        if (!expected.equalsIgnoreCase(actualChecksum)) throw new ChecksumException(algorithm, expected, actualChecksum);
    }

    private static StructStat stat(File file) throws IOException {
        try {
            return Os.stat(file.getAbsolutePath());
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.ENOENT) return null;
            throw new IOException("cannot inspect download file: " + file, error);
        }
    }
}
