package com.rover.gateway.core.logging;

import com.rover.common.util.Checks;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * 滚动文件访问日志输出目标：批量顺序追加紧凑 NDJSON，并在文件体积达到上限时按 {@code .1 .. .N} 滚动切换。
 */
public final class FileAccessLogSink implements AccessLogSink {

    private static final int IO_BUFFER_BYTES = 32 * 1024;
    private static final int LINE_BUFFER_CAPACITY = 512;

    private final Path filePath;
    private final long maxFileSizeBytes;
    private final int maxBackups;
    private final StringBuilder lineBuffer = new StringBuilder(LINE_BUFFER_CAPACITY);

    private OutputStream outputStream;
    private long currentSizeBytes;

    public FileAccessLogSink(String filePath, long maxFileSizeBytes, int maxBackups) {
        String normalizedPath = Checks.isNotBlank(
                filePath, () -> new IllegalArgumentException("filePath 不能为空"));
        Checks.isTrue(
                maxFileSizeBytes >= AccessLogSettings.MIN_MAX_FILE_SIZE_BYTES,
                () -> new IllegalArgumentException(
                        "maxFileSizeBytes 不能小于 " + AccessLogSettings.MIN_MAX_FILE_SIZE_BYTES));
        Checks.inRange(
                maxBackups,
                AccessLogSettings.MIN_MAX_BACKUPS,
                AccessLogSettings.MAX_MAX_BACKUPS,
                () -> new IllegalArgumentException("maxBackups 超出合法范围: " + maxBackups));
        this.filePath = Path.of(normalizedPath);
        this.maxFileSizeBytes = maxFileSizeBytes;
        this.maxBackups = maxBackups;
    }

    @Override
    public void writeBatch(List<AccessLogRecord> batch) throws IOException {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        ensureOpened();
        for (int i = 0; i < batch.size(); i++) {
            AccessLogRecord record = batch.get(i);
            if (record == null) {
                continue;
            }
            lineBuffer.setLength(0);
            record.appendJsonTo(lineBuffer);
            lineBuffer.append('\n');
            byte[] lineBytes = lineBuffer.toString().getBytes(StandardCharsets.UTF_8);
            if (currentSizeBytes > 0L && currentSizeBytes + lineBytes.length > maxFileSizeBytes) {
                rotate();
            }
            outputStream.write(lineBytes);
            currentSizeBytes += lineBytes.length;
        }
        outputStream.flush();
    }

    @Override
    public void flush() throws IOException {
        if (outputStream != null) {
            outputStream.flush();
        }
    }

    @Override
    public void close() throws IOException {
        if (outputStream != null) {
            try {
                outputStream.flush();
            } finally {
                outputStream.close();
                outputStream = null;
            }
        }
    }

    public Path filePath() {
        return filePath;
    }

    private void ensureOpened() throws IOException {
        if (outputStream != null) {
            return;
        }
        Path parent = filePath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        currentSizeBytes = Files.exists(filePath) ? Files.size(filePath) : 0L;
        outputStream = new BufferedOutputStream(
                Files.newOutputStream(
                        filePath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND,
                        StandardOpenOption.WRITE),
                IO_BUFFER_BYTES);
    }

    private void rotate() throws IOException {
        close();
        if (maxBackups > 0) {
            Path oldest = backupPath(maxBackups);
            Files.deleteIfExists(oldest);
            for (int index = maxBackups - 1; index >= 1; index--) {
                Path source = backupPath(index);
                if (Files.exists(source)) {
                    moveReplace(source, backupPath(index + 1));
                }
            }
            if (Files.exists(filePath)) {
                moveReplace(filePath, backupPath(1));
            }
        } else {
            Files.deleteIfExists(filePath);
        }
        outputStream = new BufferedOutputStream(
                Files.newOutputStream(
                        filePath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE),
                IO_BUFFER_BYTES);
        currentSizeBytes = 0L;
    }

    private Path backupPath(int index) {
        return filePath.resolveSibling(filePath.getFileName().toString() + "." + index);
    }

    private static void moveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
