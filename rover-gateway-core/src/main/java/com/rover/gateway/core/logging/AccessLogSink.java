package com.rover.gateway.core.logging;

import com.rover.common.util.Checks;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 访问日志批量刷盘输出目标抽象：由后台刷盘线程独占调用，无需调用方加锁。
 */
public interface AccessLogSink extends AutoCloseable {

    /** 批量写出结构化访问日志记录。 */
    void writeBatch(List<AccessLogRecord> batch) throws IOException;

    /** 主动刷新输出缓冲区。 */
    default void flush() throws IOException {
    }

    /** 关闭并释放底层 I/O 资源。 */
    @Override
    default void close() throws IOException {
    }

    /** 根据 {@link AccessLogSettings} 创建内置输出目标实现（stdout / file / http）。 */
    static AccessLogSink create(AccessLogSettings settings) {
        Checks.isNotNull(settings, () -> new IllegalArgumentException("AccessLogSettings 不能为空"));
        return switch (settings.sinkType()) {
            case STDOUT -> new StdoutAccessLogSink(System.out);
            case FILE -> new FileAccessLogSink(
                    settings.filePath(),
                    settings.maxFileSizeBytes(),
                    settings.maxBackups());
            case HTTP -> new HttpAccessLogSink(
                    settings.httpEndpoint(),
                    settings.httpTimeoutMs(),
                    settings.httpHeaders(),
                    settings.httpFormat());
        };
    }

    /** 标准输出批量 NDJSON Sink（可注入自定义 {@link PrintStream} 供测试捕获）。 */
    final class StdoutAccessLogSink implements AccessLogSink {

        private static final int ESTIMATED_BYTES_PER_LINE = 256;

        private final PrintStream out;
        private final StringBuilder buffer = new StringBuilder(ESTIMATED_BYTES_PER_LINE * 8);

        public StdoutAccessLogSink(PrintStream out) {
            this.out = Checks.isNotNull(out, () -> new IllegalArgumentException("PrintStream 不能为空"));
        }

        @Override
        public void writeBatch(List<AccessLogRecord> batch) throws IOException {
            if (batch == null || batch.isEmpty()) {
                return;
            }
            buffer.setLength(0);
            for (int i = 0; i < batch.size(); i++) {
                AccessLogRecord record = batch.get(i);
                if (record != null) {
                    record.appendJsonTo(buffer);
                    buffer.append('\n');
                }
            }
            if (buffer.isEmpty()) {
                return;
            }
            out.write(buffer.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void flush() {
            out.flush();
        }
    }
}
