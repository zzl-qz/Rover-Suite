package com.rover.gateway.core.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 按秒环形窗口。槽位存「单调累加器 + 基线」，读时用 delta 得出该秒数据，
 * 清零只发生在秒切换瞬间且持槽位锁，正常请求路径无锁竞争。
 */
final class MetricsTimeRing {

    /** 每秒耗时样本蓄水池容量（2 的幂次，够算 P99 且内存极小）。 */
    static final int RESERVOIR_SIZE = 64;
    private static final int RESERVOIR_SHIFT = 6;
    private static final int RESERVOIR_MASK = RESERVOIR_SIZE - 1;

    private final Slot[] slots;

    MetricsTimeRing(int seconds) {
        this.slots = new Slot[seconds];
        for (int i = 0; i < seconds; i++) {
            slots[i] = new Slot();
        }
    }

    /** 记录一个样本到对应秒槽位。 */
    void record(long epochSecond, long costMillis, boolean error) {
        record(epochSecond, costMillis, error, 200, false, false);
    }

    /** 记录一个样本，并按状态码归进近窗四桶。 */
    void record(long epochSecond, long costMillis, boolean error, int statusCode) {
        record(epochSecond, costMillis, error, statusCode, false, false);
    }

    /**
     * 完整重载：额外把连接失败/超时纳入按秒窗口，使它们也能给出窗口口径而非累计值。
     * 旧重载统一委托到这里并传 false，保证既有调用点行为不变。
     */
    void record(long epochSecond, long costMillis, boolean error, int statusCode,
                boolean connectFail, boolean timeout) {
        Slot slot = slots[(int) Math.floorMod(epochSecond, slots.length)];
        if (slot.stamp != epochSecond) {
            synchronized (slot) {
                if (slot.stamp != epochSecond) {
                    // 先取基线再发布新 stamp，保证看到新 stamp 的线程必看到新基线
                    slot.baseCount = slot.count.sum();
                    slot.baseSum = slot.sumMillis.sum();
                    slot.baseErrors = slot.errors.sum();
                    slot.base2xx = slot.s2.sum();
                    slot.base3xx = slot.s3.sum();
                    slot.base4xx = slot.s4.sum();
                    slot.base5xx = slot.s5.sum();
                    slot.baseConnectFail = slot.connectFailCount.sum();
                    slot.baseTimeout = slot.timeoutCount.sum();
                    slot.maxMillis.set(0);
                    slot.sampleSize.set(0);
                    slot.sampleCount.set(0);
                    slot.stamp = epochSecond;
                }
            }
        }
        slot.count.increment();
        slot.sumMillis.add(costMillis);
        if (error) {
            slot.errors.increment();
        }
        if (connectFail) {
            slot.connectFailCount.increment();
        }
        if (timeout) {
            slot.timeoutCount.increment();
        }
        addStatusBucket(slot, statusCode);
        long currentMax = slot.maxMillis.get();
        while (costMillis > currentMax) {
            if (slot.maxMillis.compareAndSet(currentMax, costMillis)) {
                break;
            }
            currentMax = slot.maxMillis.get();
        }
        reservoirAdd(slot, epochSecond, costMillis);
    }

    /** 某一秒的请求数（过期秒返回 0）。 */
    long countAt(long epochSecond) {
        Slot slot = slots[(int) Math.floorMod(epochSecond, slots.length)];
        return slot.stamp == epochSecond ? slot.count.sum() - slot.baseCount : 0;
    }

    /** 汇总窗口内各秒数据。 */
    WindowView view(long nowSecond, int windowSeconds) {
        WindowView view = new WindowView();
        List<Long> sampleList = new ArrayList<>();
        long actualSeconds = 0;
        for (long second = nowSecond - windowSeconds + 1; second <= nowSecond; second++) {
            Slot slot = slots[(int) Math.floorMod(second, slots.length)];
            if (slot.stamp != second) {
                continue;
            }
            long count = Math.max(0, slot.count.sum() - slot.baseCount);
            long sum = Math.max(0, slot.sumMillis.sum() - slot.baseSum);
            long errs = Math.max(0, slot.errors.sum() - slot.baseErrors);
            long s2 = Math.max(0, slot.s2.sum() - slot.base2xx);
            long s3 = Math.max(0, slot.s3.sum() - slot.base3xx);
            long s4 = Math.max(0, slot.s4.sum() - slot.base4xx);
            long s5 = Math.max(0, slot.s5.sum() - slot.base5xx);
            long cf = Math.max(0, slot.connectFailCount.sum() - slot.baseConnectFail);
            long to = Math.max(0, slot.timeoutCount.sum() - slot.baseTimeout);
            // 秒切换瞬间的极小并发误差可能导致 delta 为负，夹到 0 保证展示自洽
            view.requestCount += count;
            view.sumMillis += sum;
            view.errorCount += errs;
            view.status2xx += s2;
            view.status3xx += s3;
            view.status4xx += s4;
            view.status5xx += s5;
            view.connectFail += cf;
            view.timeout += to;
            view.maxMillis = Math.max(view.maxMillis, slot.maxMillis.get());
            actualSeconds++;
            int size = Math.min(slot.sampleSize.get(), RESERVOIR_SIZE);
            for (int i = 0; i < size; i++) {
                sampleList.add(slot.samples[i]);
            }
        }
        view.actualSeconds = Math.max(1, actualSeconds);
        view.samples = toPrimitive(sampleList);
        return view;
    }

    private static void addStatusBucket(Slot slot, int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            slot.s2.increment();
        } else if (statusCode >= 300 && statusCode < 400) {
            slot.s3.increment();
        } else if (statusCode >= 400 && statusCode < 500) {
            slot.s4.increment();
        } else {
            slot.s5.increment();
        }
    }

    /**
     * 无偏步长蓄水池采样（Algorithm R 的 O(log N) 原子操作等价实现）：
     * 前 64 个样本精确填满蓄水池；满池后按 2 的幂次步长 {@code stride <= approx / 64}
     * 先做纯线程本地随机过滤，仅以 {@code 1 / stride} 概率推进 {@code sampleCount}
     * 并以条件概率 {@code (64 * stride) / seen} 均匀替换，使任意样本留存概率仍严格为 {@code 64 / seen}，
     * 同时把每秒 100k+ 次全局 CAS 压低至 O(log N)（约 700 次）。
     */
    private static void reservoirAdd(Slot slot, long epochSecond, long costMillis) {
        if (slot.sampleSize.get() < RESERVOIR_SIZE) {
            long seen = slot.sampleCount.incrementAndGet();
            if (seen <= RESERVOIR_SIZE) {
                slot.samples[(int) (seen - 1)] = costMillis;
                slot.sampleSize.incrementAndGet();
                return;
            }
            long replaceIndex = ThreadLocalRandom.current().nextLong(seen);
            if (replaceIndex < RESERVOIR_SIZE) {
                slot.samples[(int) replaceIndex] = costMillis;
            }
            return;
        }
        long approx = slot.sampleCount.get();
        long stride = Long.highestOneBit(approx >>> RESERVOIR_SHIFT);
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (stride <= 1L) {
            long seen = slot.sampleCount.incrementAndGet();
            long replaceIndex = rng.nextLong(seen);
            if (replaceIndex < RESERVOIR_SIZE) {
                slot.samples[(int) replaceIndex] = costMillis;
            }
            return;
        }
        if ((rng.nextLong() & (stride - 1L)) != 0L) {
            return;
        }
        if (slot.stamp != epochSecond) {
            return;
        }
        long seen = slot.sampleCount.addAndGet(stride);
        long threshold = stride << RESERVOIR_SHIFT;
        long pick = rng.nextLong(seen);
        if (pick < threshold) {
            slot.samples[(int) (pick & RESERVOIR_MASK)] = costMillis;
        }
    }

    private static long[] toPrimitive(List<Long> list) {
        long[] array = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            array[i] = list.get(i);
        }
        return array;
    }

    /** 单个秒槽位。 */
    static final class Slot {
        volatile long stamp;
        volatile long baseCount;
        volatile long baseSum;
        volatile long baseErrors;
        volatile long base2xx;
        volatile long base3xx;
        volatile long base4xx;
        volatile long base5xx;
        volatile long baseConnectFail;
        volatile long baseTimeout;
        final LongAdder count = new LongAdder();
        final LongAdder sumMillis = new LongAdder();
        final LongAdder errors = new LongAdder();
        final LongAdder s2 = new LongAdder();
        final LongAdder s3 = new LongAdder();
        final LongAdder s4 = new LongAdder();
        final LongAdder s5 = new LongAdder();
        final LongAdder connectFailCount = new LongAdder();
        final LongAdder timeoutCount = new LongAdder();
        final AtomicLong maxMillis = new AtomicLong();
        final long[] samples = new long[RESERVOIR_SIZE];
        final AtomicInteger sampleSize = new AtomicInteger();
        final AtomicLong sampleCount = new AtomicLong();
    }

    /** 窗口汇总结果。 */
    static final class WindowView {
        long requestCount;
        long sumMillis;
        long errorCount;
        long maxMillis;
        long actualSeconds;
        long status2xx;
        long status3xx;
        long status4xx;
        long status5xx;
        long connectFail;
        long timeout;
        long[] samples = new long[0];
    }
}
