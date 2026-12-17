package com.rover.gateway.core.proxy;

import io.netty.util.concurrent.FastThreadLocal;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 热路径无锁请求号生成器：
 * 基于 Netty {@link FastThreadLocal} 为每条线程分配独占前缀（进程启动种子 + 线程槽位号），
 * 热路径仅做线程本地自增与单 {@code char[]} Hex 编码，零全局 CAS、零 {@code System.nanoTime()}，
 * 保证跨线程全局唯一、单线程单调递增且日志可读。
 */
final class RequestIds {

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final int HEX_SHIFT = 4;
    private static final long HEX_MASK = 0xFL;
    private static final int SEED_HEX_LEN = 8;
    private static final int THREAD_HEX_LEN = 8;
    private static final int PREFIX_LEN = SEED_HEX_LEN + THREAD_HEX_LEN;
    private static final int SEQ_HEX_LEN = 16;
    private static final int ID_LEN = PREFIX_LEN + SEQ_HEX_LEN;

    /** 进程级启动种子（低 32 位毫秒时间戳），避免重启后短期日志号碰撞。 */
    private static final long PROCESS_SEED = System.currentTimeMillis() & 0xFFFF_FFFFL;
    /** 仅在每条线程首次生成时自增一次，热路径零 CAS。 */
    private static final AtomicLong THREAD_SLOT_SEQ = new AtomicLong();

    private static final FastThreadLocal<ThreadGenerator> GENERATORS = new FastThreadLocal<>() {
        @Override
        protected ThreadGenerator initialValue() {
            return new ThreadGenerator(PROCESS_SEED, THREAD_SLOT_SEQ.incrementAndGet());
        }
    };

    private RequestIds() {
    }

    static String next() {
        return GENERATORS.get().next();
    }

    private static final class ThreadGenerator {

        private final char[] buffer = new char[ID_LEN];
        private long sequence;

        private ThreadGenerator(long processSeed, long threadSlot) {
            writeFixedHex(buffer, 0, SEED_HEX_LEN, processSeed);
            writeFixedHex(buffer, SEED_HEX_LEN, THREAD_HEX_LEN, threadSlot);
            Arrays.fill(buffer, PREFIX_LEN, ID_LEN, '0');
        }

        private String next() {
            long value = ++sequence;
            if (value == 0L) {
                Arrays.fill(buffer, PREFIX_LEN, ID_LEN, '0');
                return new String(buffer);
            }
            int idx = ID_LEN - 1;
            while (value != 0L && idx >= PREFIX_LEN) {
                buffer[idx--] = HEX_DIGITS[(int) (value & HEX_MASK)];
                value >>>= HEX_SHIFT;
            }
            return new String(buffer);
        }

        private static void writeFixedHex(char[] target, int offset, int length, long value) {
            long remaining = value;
            for (int i = offset + length - 1; i >= offset; i--) {
                target[i] = HEX_DIGITS[(int) (remaining & HEX_MASK)];
                remaining >>>= HEX_SHIFT;
            }
        }
    }
}
