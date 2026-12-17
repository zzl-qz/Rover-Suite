package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.util.concurrent.FastThreadLocalThread;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 验证无锁 FastThreadLocal 请求号生成器的全局唯一性、单线程单调性与格式合法性。 */
class RequestIdsTest {

    private static final Pattern LOWER_HEX_32 = Pattern.compile("^[0-9a-f]{32}$");

    @Test
    void nextIsUniqueAcrossThreadsAndMonotonicPerThread() throws Exception {
        int threads = 16;
        int idsPerThread = 10_000;
        Set<String> allIds = ConcurrentHashMap.newKeySet(threads * idsPerThread);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            Runnable worker = () -> {
                try {
                    start.await();
                    String previous = null;
                    for (int i = 0; i < idsPerThread; i++) {
                        String id = RequestIds.next();
                        assertTrue(LOWER_HEX_32.matcher(id).matches(), "非法请求号格式: " + id);
                        if (previous != null) {
                            assertTrue(id.compareTo(previous) > 0, "同线程请求号必须严格单调递增");
                        }
                        assertTrue(allIds.add(id), "出现重复请求号: " + id);
                        previous = id;
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                } finally {
                    done.countDown();
                }
            };
            // 一半使用 Netty FastThreadLocalThread，一半使用普通 JDK 线程，双路径同时验证。
            Thread thread = (t % 2 == 0)
                    ? new FastThreadLocalThread(worker, "ftl-reqid-" + t)
                    : new Thread(worker, "std-reqid-" + t);
            thread.start();
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw new AssertionError("多线程生成请求号校验失败", failure.get());
        }
        assertEquals(threads * idsPerThread, allIds.size());
    }
}
