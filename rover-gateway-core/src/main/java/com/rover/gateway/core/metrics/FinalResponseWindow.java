package com.rover.gateway.core.metrics;

import com.rover.common.util.Checks;
import com.rover.gateway.core.trace.ResponseObservation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 按完成时间统计最终请求，独立于重试次数与 trace 采样。固定 300 个秒槽；每槽最多 256 个资源维度。
 * 热路径完全无锁：每槽持有不可变引用的 {@link SecondBucket}，仅在秒切换瞬间双重检查替换；
 * 桶内全部指标与 18 个延迟直方图桶基于 {@link LongAdder} 无锁累加，读快照直接读取目标秒桶不阻塞写入。
 */
public final class FinalResponseWindow {

    static final int RETENTION_SECONDS = 300;
    static final int MAX_DIMENSIONS_PER_SECOND = 256;

    private static final long MILLIS_PER_SECOND = 1000L;
    private static final double P95_QUANTILE = 0.95;
    private static final int HTTP_5XX_MIN = 500;
    private static final int HTTP_5XX_MAX_EXCLUSIVE = 600;
    private static final String ORIGIN_UPSTREAM = "UPSTREAM";
    private static final String ORIGIN_GATEWAY = "GATEWAY";
    private static final String TAG_NONE = "NONE";
    private static final String QUALITY_OUT_OF_RANGE = "OUT_OF_RANGE";
    private static final String QUALITY_PARTIAL = "PARTIAL";
    private static final String QUALITY_EMPTY = "EMPTY";
    private static final String QUALITY_AVAILABLE = "AVAILABLE";
    private static final long[] BOUNDS = {
            1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048,
            4096, 8192, 16384, 32768, 65536, Long.MAX_VALUE
    };

    private final Slot[] slots = new Slot[RETENTION_SECONDS];
    private final long startedAtMillis;

    public FinalResponseWindow(long startedAtMillis) {
        this.startedAtMillis = startedAtMillis;
        Arrays.setAll(slots, ignored -> new Slot());
    }

    public void record(long completedAtMillis, int status, long durationMillis, ResponseObservation observation) {
        long second = Math.floorDiv(completedAtMillis, MILLIS_PER_SECOND);
        Slot slot = slots[(int) Math.floorMod(second, slots.length)];
        SecondBucket bucket = slot.getOrAdvance(second);
        if (bucket == null) {
            return;
        }
        BucketCounts counts = bucket.resolveOrDrop(Key.of(observation));
        if (counts == null) {
            return;
        }
        counts.add(status, durationMillis, observation);
    }

    /** [fromMillis, toMillis]；最前一秒对齐，明确暴露启动覆盖和维度截断。 */
    public Map<String, Object> snapshot(String routeId, int windowSeconds, long nowMillis) {
        int seconds = Math.min(RETENTION_SECONDS, Math.max(1, windowSeconds));
        long lastSecond = Math.floorDiv(nowMillis, MILLIS_PER_SECOND);
        long from = (lastSecond - seconds + 1) * MILLIS_PER_SECOND;
        return collect(routeId, from, nowMillis, Math.max(from, startedAtMillis), nowMillis, nowMillis);
    }

    /** 历史查询只取完整秒槽，绝不把边界秒的其他请求混入指定区间。 */
    public Map<String, Object> snapshotRange(String routeId, long fromMillis, long toMillis, long nowMillis) {
        boolean valid = fromMillis >= 0
                && toMillis >= fromMillis
                && toMillis <= nowMillis
                && toMillis - fromMillis <= RETENTION_SECONDS * MILLIS_PER_SECOND;
        Checks.isTrue(valid, () -> new IllegalArgumentException("历史窗口必须在过去且最长 300 秒"));

        long retainedFrom = (Math.floorDiv(nowMillis, MILLIS_PER_SECOND) - RETENTION_SECONDS + 1)
                * MILLIS_PER_SECOND;
        long from = Math.max(fromMillis, Math.max(startedAtMillis, retainedFrom));
        long coverageFrom = (Math.floorDiv(from, MILLIS_PER_SECOND)
                + (from % MILLIS_PER_SECOND == 0 ? 0 : 1)) * MILLIS_PER_SECOND;
        long coverageTo = toMillis == nowMillis
                ? nowMillis
                : Math.floorDiv(toMillis + 1, MILLIS_PER_SECOND) * MILLIS_PER_SECOND - 1;
        return collect(routeId, fromMillis, toMillis, coverageFrom, coverageTo, nowMillis);
    }

    private Map<String, Object> collect(String routeId, long requestedFrom, long requestedTo,
                                        long coverageFrom, long coverageTo, long nowMillis) {
        boolean outOfRange = coverageTo < coverageFrom;
        long firstSecond = Math.floorDiv(coverageFrom, MILLIS_PER_SECOND);
        long lastSecond = Math.floorDiv(coverageTo, MILLIS_PER_SECOND);

        Counts total = new Counts();
        Map<Key, Counts> dimensions = new LinkedHashMap<>();
        Map<Key, Counts> versions = new LinkedHashMap<>();
        long dropped = 0;

        for (long second = firstSecond; !outOfRange && second <= lastSecond; second++) {
            SecondBucket bucket = slots[(int) Math.floorMod(second, slots.length)].getIfMatches(second);
            if (bucket == null) {
                continue;
            }
            dropped += bucket.droppedDimensions.sum();
            for (Map.Entry<Key, BucketCounts> entry : bucket.rows.entrySet()) {
                Key key = entry.getKey();
                if (!Objects.equals(routeId, key.routeId)) {
                    continue;
                }
                Counts snapshot = entry.getValue().snapshot();
                if (snapshot.requests == 0) {
                    continue;
                }
                total.merge(snapshot);
                mergeBounded(dimensions, key, snapshot);
                mergeBounded(versions, key.withoutHostPort(), snapshot);
            }
        }

        Map<String, Object> result = total.json();
        result.put("schemaVersion", 1);
        result.put("routeId", routeId);
        result.put("requestedFromMillis", requestedFrom);
        result.put("requestedToMillis", requestedTo);
        result.put("coverageFromMillis", outOfRange ? null : coverageFrom);
        result.put("coverageToMillis", outOfRange ? null : coverageTo);
        result.put("observedAtMillis", nowMillis);
        result.put("timeBasis", "REQUEST_COMPLETED");
        result.put("resolutionMillis", (int) MILLIS_PER_SECOND);
        result.put("samplingMode", "ALL_FINAL_REQUESTS");
        result.put("droppedDimensionRequests", dropped);
        result.put("dimensionsLimit", MAX_DIMENSIONS_PER_SECOND);
        boolean truncated = dimensions.size() >= MAX_DIMENSIONS_PER_SECOND;
        result.put("dimensionsMayBeTruncated", truncated);
        if (dropped > 0 || outOfRange) {
            result.put("final5xxRate", null);
        }

        boolean partial = coverageFrom > requestedFrom || coverageTo < requestedTo || dropped > 0 || truncated;
        result.put("qualityStatus", qualityStatus(outOfRange, partial, total.requests));
        result.put("limitations", buildLimitations(outOfRange, partial, dropped, truncated));
        result.put("dimensions", buildDimensionRows(dimensions));
        result.put("versions", buildVersionRows(versions));
        return result;
    }

    /** 2 的幂次上界直方图定位，O(1) 无循环分支，等价于首项满足 cost <= BOUNDS[i] 的索引。 */
    static int histogramIndex(long cost) {
        if (cost <= 1L) {
            return 0;
        }
        int bitWidth = Long.SIZE - Long.numberOfLeadingZeros(cost - 1L);
        return Math.min(bitWidth, BOUNDS.length - 1);
    }

    private static void mergeBounded(Map<Key, Counts> target, Key key, Counts count) {
        if (target.containsKey(key) || target.size() < MAX_DIMENSIONS_PER_SECOND) {
            target.computeIfAbsent(key, ignored -> new Counts()).merge(count);
        }
    }

    private static String qualityStatus(boolean outOfRange, boolean partial, long requests) {
        if (outOfRange) {
            return QUALITY_OUT_OF_RANGE;
        }
        if (partial) {
            return QUALITY_PARTIAL;
        }
        return requests == 0 ? QUALITY_EMPTY : QUALITY_AVAILABLE;
    }

    private static List<String> buildLimitations(boolean outOfRange, boolean partial,
                                                 long dropped, boolean truncated) {
        List<String> limitations = new ArrayList<>();
        if (outOfRange) {
            limitations.add("本次启动及 300 秒保留期内没有覆盖该时段的完整秒槽，不能据零计数判断无故障。");
        } else if (partial) {
            limitations.add("窗口仅覆盖保留期与本次启动之后的完整秒槽；请按实际 coverage 范围解读计数。");
        }
        if (dropped > 0) {
            limitations.add("维度容量达到上限；请求数是下界，不能据此计算完整错误率或排除未列资源故障。");
        }
        if (truncated) {
            limitations.add("详细维度最多列出 256 行，不能据列表排除未列资源故障。");
        }
        return limitations;
    }

    private static List<Map<String, Object>> buildDimensionRows(Map<Key, Counts> dimensions) {
        List<Map<String, Object>> rows = new ArrayList<>(dimensions.size());
        dimensions.forEach((key, counts) -> {
            Map<String, Object> row = counts.json();
            row.put("resourceUid", key.resourceUid);
            row.put("generation", key.generation);
            row.put("serviceName", key.serviceName);
            row.put("group", key.group);
            row.put("hostPort", key.hostPort);
            rows.add(row);
        });
        return rows;
    }

    private static List<Map<String, Object>> buildVersionRows(Map<Key, Counts> versions) {
        List<Map<String, Object>> versionRows = new ArrayList<>(versions.size());
        versions.forEach((key, counts) -> {
            Map<String, Object> row = counts.json();
            row.put("resourceUid", key.resourceUid);
            row.put("generation", key.generation);
            row.put("serviceName", key.serviceName);
            row.put("group", key.group);
            row.put("aggregation", "SERVICE_VERSION");
            versionRows.add(row);
        });
        return versionRows;
    }

    private record Key(String routeId, String resourceUid, long generation, String serviceName,
                       String group, String hostPort) {

        static Key of(ResponseObservation observation) {
            return new Key(
                    observation.routeId(),
                    observation.resourceUid(),
                    observation.generation(),
                    observation.serviceName(),
                    observation.group(),
                    observation.hostPort());
        }

        Key withoutHostPort() {
            return new Key(routeId, resourceUid, generation, serviceName, group, null);
        }
    }

    /** 固定环形槽位：持有当前秒桶的 volatile 引用，仅秒切换时加槽锁替换。 */
    private static final class Slot {
        private static final SecondBucket EMPTY = new SecondBucket(Long.MIN_VALUE);

        private volatile SecondBucket current = EMPTY;

        SecondBucket getOrAdvance(long second) {
            SecondBucket bucket = current;
            if (bucket.second == second) {
                return bucket;
            }
            if (bucket.second > second) {
                // 延迟写入不能覆盖已经复用的新槽。
                return null;
            }
            synchronized (this) {
                bucket = current;
                if (bucket.second == second) {
                    return bucket;
                }
                if (bucket.second > second) {
                    return null;
                }
                SecondBucket next = new SecondBucket(second);
                current = next;
                return next;
            }
        }

        SecondBucket getIfMatches(long second) {
            SecondBucket bucket = current;
            return bucket.second == second ? bucket : null;
        }
    }

    /** 单秒维度容器：已存在维度与超限拒收路径均完全无锁，仅首次新增维度（每秒至多 256 次）串行准入。 */
    private static final class SecondBucket {
        final long second;
        final ConcurrentHashMap<Key, BucketCounts> rows = new ConcurrentHashMap<>();
        final LongAdder droppedDimensions = new LongAdder();
        final AtomicInteger dimensionCount = new AtomicInteger();

        SecondBucket(long second) {
            this.second = second;
        }

        BucketCounts resolveOrDrop(Key key) {
            BucketCounts existing = rows.get(key);
            if (existing != null) {
                return existing;
            }
            if (dimensionCount.get() >= MAX_DIMENSIONS_PER_SECOND) {
                // dimensionCount 在 rows.put 之后自增；此处复查保证刚放行的第 256 个维度绝不被误丢。
                existing = rows.get(key);
                if (existing != null) {
                    return existing;
                }
                droppedDimensions.increment();
                return null;
            }
            synchronized (this) {
                existing = rows.get(key);
                if (existing != null) {
                    return existing;
                }
                if (dimensionCount.get() >= MAX_DIMENSIONS_PER_SECOND) {
                    droppedDimensions.increment();
                    return null;
                }
                BucketCounts created = new BucketCounts();
                rows.put(key, created);
                dimensionCount.incrementAndGet();
                return created;
            }
        }
    }

    /** 并发无锁写入桶：全部指标与 18 个延迟直方图桶使用 LongAdder，消除高并发 CAS/锁争用。 */
    private static final class BucketCounts {
        final LongAdder final5xx = new LongAdder();
        final LongAdder upstream5xx = new LongAdder();
        final LongAdder gateway5xx = new LongAdder();
        final LongAdder incomplete = new LongAdder();
        final LongAdder attempts = new LongAdder();
        final LongAdder sumMillis = new LongAdder();
        final ConcurrentHashMap<String, LongAdder> reasons = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, LongAdder> phases = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, LongAdder> origins = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, LongAdder> attemptPhases = new ConcurrentHashMap<>();
        final LongAdder[] histogram = new LongAdder[BOUNDS.length];

        BucketCounts() {
            Arrays.setAll(histogram, ignored -> new LongAdder());
        }

        void add(int status, long cost, ResponseObservation observation) {
            // 先写直方图桶（即请求总数来源），再写派生计数；与 snapshot() 倒序读取配合，保证并发读下总数与直方图严格一致。
            histogram[histogramIndex(cost)].increment();
            sumMillis.add(Math.max(0L, cost));
            if (status >= HTTP_5XX_MIN && status < HTTP_5XX_MAX_EXCLUSIVE) {
                final5xx.increment();
                if (ORIGIN_UPSTREAM.equals(observation.responseOrigin())) {
                    upstream5xx.increment();
                } else if (ORIGIN_GATEWAY.equals(observation.responseOrigin())) {
                    gateway5xx.increment();
                }
            }
            if (!observation.responseComplete()) {
                incomplete.increment();
            }
            incrementTag(origins, observation.responseOrigin());
            incrementTag(phases, observation.failurePhase());
            incrementTag(reasons, observation.rejectReason());
            List<ResponseObservation.Attempt> attemptList = observation.attempts();
            int attemptSize = attemptList.size();
            if (attemptSize > 0) {
                attempts.add(attemptSize);
                for (int i = 0; i < attemptSize; i++) {
                    incrementTag(attemptPhases, attemptList.get(i).failurePhase());
                }
            }
        }

        /** 拍取单次读快照，保证同一维度的 total/dimensions/versions 聚合口径完全自洽。 */
        Counts snapshot() {
            Counts copy = new Counts();
            copyTags(copy.attemptPhases, attemptPhases);
            copyTags(copy.reasons, reasons);
            copyTags(copy.phases, phases);
            copyTags(copy.origins, origins);
            copy.attempts = attempts.sum();
            copy.incomplete = incomplete.sum();
            copy.upstream5xx = upstream5xx.sum();
            copy.gateway5xx = gateway5xx.sum();
            copy.final5xx = final5xx.sum();
            copy.sumMillis = sumMillis.sum();
            long total = 0L;
            for (int i = 0; i < histogram.length; i++) {
                long count = histogram[i].sum();
                copy.histogram[i] = count;
                total += count;
            }
            copy.requests = total;
            return copy;
        }

        private static void incrementTag(ConcurrentHashMap<String, LongAdder> map, String key) {
            if (key == null || key.isBlank() || TAG_NONE.equals(key)) {
                return;
            }
            LongAdder counter = map.get(key);
            if (counter == null) {
                counter = map.computeIfAbsent(key, ignored -> new LongAdder());
            }
            counter.increment();
        }

        private static void copyTags(Map<String, Long> into, ConcurrentHashMap<String, LongAdder> from) {
            from.forEach((key, adder) -> {
                long value = adder.sum();
                if (value > 0L) {
                    into.put(key, value);
                }
            });
        }
    }

    /** 读路径单线程聚合累加器：承接多秒快照合并与 JSON 序列化。 */
    private static final class Counts {
        long requests;
        long final5xx;
        long upstream5xx;
        long gateway5xx;
        long incomplete;
        long attempts;
        long sumMillis;
        final Map<String, Long> reasons = new LinkedHashMap<>();
        final Map<String, Long> phases = new LinkedHashMap<>();
        final Map<String, Long> origins = new LinkedHashMap<>();
        final Map<String, Long> attemptPhases = new LinkedHashMap<>();
        final long[] histogram = new long[BOUNDS.length];

        void merge(Counts other) {
            requests += other.requests;
            final5xx += other.final5xx;
            upstream5xx += other.upstream5xx;
            gateway5xx += other.gateway5xx;
            incomplete += other.incomplete;
            attempts += other.attempts;
            sumMillis += other.sumMillis;
            mergeMap(reasons, other.reasons);
            mergeMap(phases, other.phases);
            mergeMap(origins, other.origins);
            mergeMap(attemptPhases, other.attemptPhases);
            for (int i = 0; i < histogram.length; i++) {
                histogram[i] += other.histogram[i];
            }
        }

        Map<String, Object> json() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("finalRequests", requests);
            result.put("final5xx", final5xx);
            result.put("upstream5xx", upstream5xx);
            result.put("gateway5xx", gateway5xx);
            result.put("incompleteResponses", incomplete);
            result.put("attemptCount", attempts);
            result.put("final5xxRate", requests == 0 ? null : final5xx / (double) requests);
            result.put("avgMillis", requests == 0 ? null : sumMillis / (double) requests);
            result.put("responseOrigins", Map.copyOf(origins));
            result.put("failurePhases", Map.copyOf(phases));
            result.put("attemptFailurePhases", Map.copyOf(attemptPhases));
            result.put("rejectReasons", Map.copyOf(reasons));
            result.put("latencyBucketUpperBoundsMillis", BOUNDS.clone());
            result.put("latencyBucketCounts", histogram.clone());
            result.put("latencySamples", requests);
            result.put("p95Method", "HISTOGRAM_UPPER_BOUND");
            result.put("p95UpperBoundMillis", p95UpperBound());
            return result;
        }

        private Long p95UpperBound() {
            long rank = (long) Math.ceil(requests * P95_QUANTILE);
            long seen = 0;
            for (int i = 0; requests > 0 && i < histogram.length; i++) {
                seen += histogram[i];
                if (seen >= rank) {
                    return BOUNDS[i];
                }
            }
            return null;
        }

        private static void mergeMap(Map<String, Long> into, Map<String, Long> from) {
            from.forEach((key, value) -> into.merge(key, value, Long::sum));
        }
    }
}
