package com.rover.gateway.core.route;

import com.rover.common.spi.filter.RequestContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 零依赖压缩段基数树（Compressed Segment Radix Tree，灵感源自 APISIX {@code lua-resty-radixtree}）。
 *
 * <p>构建期一次性完成：
 * <ol>
 *   <li>将路径按段插入临时构树节点，并预编译每条路由的方法位掩码、Host 匹配器与正则/集合条件；</li>
 *   <li>压缩单分支无路由挂载的静态段链（Radix Path Compression），减少树深与哈希查找次数；</li>
 *   <li>统计全表是否存在 Host 限制，并为纯静态路由路径构建与完整树语义 100% 等价的 O(1) 哈希快路径；</li>
 *   <li>将每个节点的候选数组按特异性降序冻结为不可变结构，运行期无锁并发安全。</li>
 * </ol>
 *
 * <p>查询期纯静态路径命中 O(1) 零分配快路径，其余路径复杂度为 {@code O(路径段深度)}，
 * 不使用 {@code String.split} 或运行期正则编译，无路径参数捕获时零分配返回 {@link Map#of()}。
 */
public final class RadixRouteTree {

    private static final CompiledRoute[] EMPTY_ROUTES = new CompiledRoute[0];
    private static final String[] EMPTY_SEGMENTS = new String[0];
    private static final String HOST_HEADER = "host";
    /** 小扇出静态子节点阈值：<= 4 个子节点直接用数组 + regionMatches 零分配扫描，跳过 path.substring 与 HashMap 查找。 */
    private static final int SMALL_CHILD_THRESHOLD = 4;

    private final Node root;
    private final int routeCount;
    private final int maxParamDepth;
    private final boolean hasAnyHostRestriction;
    private final Map<String, StaticFastEntry> staticFastPath;

    private RadixRouteTree(
            Node root,
            int routeCount,
            int maxParamDepth,
            boolean hasAnyHostRestriction,
            Map<String, StaticFastEntry> staticFastPath) {
        this.root = root;
        this.routeCount = routeCount;
        this.maxParamDepth = maxParamDepth;
        this.hasAnyHostRestriction = hasAnyHostRestriction;
        this.staticFastPath = staticFastPath;
    }

    /** 根据路由列表构建不可变压缩基数树。 */
    public static RadixRouteTree build(List<RouteConfig> routes) {
        if (routes == null || routes.isEmpty()) {
            return new RadixRouteTree(Node.empty(), 0, 0, false, null);
        }
        BuilderNode builderRoot = new BuilderNode();
        int count = 0;
        int maxParams = 0;
        boolean anyHostRestriction = false;
        Set<String> staticPaths = new LinkedHashSet<>();
        Map<String, List<CompiledRoute>> staticExactByPath = new HashMap<>();
        Map<String, List<CompiledRoute>> staticPrefixByPath = new HashMap<>();
        Map<String, List<CompiledRoute>> dynamicByFirstSeg = new HashMap<>();
        List<CompiledRoute> dynamicOpenFirstSeg = new ArrayList<>();

        for (int i = 0; i < routes.size(); i++) {
            RouteConfig route = routes.get(i);
            if (route == null || route.getBusinessPrefix() == null || route.getBusinessPrefix().isBlank()) {
                continue;
            }
            RoutePathPattern pattern = RoutePathPattern.parse(route.getBusinessPrefix());
            CompiledRoute compiled = CompiledRoute.compile(route, pattern, i);
            insert(builderRoot, compiled);
            count++;
            if (compiled.paramNames.length > maxParams) {
                maxParams = compiled.paramNames.length;
            }
            if (compiled.hasHostRestriction) {
                anyHostRestriction = true;
            }
            if (compiled.paramNames.length == 0 && !pattern.hasWildcard()) {
                String plainPath = RoutePathPattern.stripExactMarker(pattern.normalizedPattern());
                staticPaths.add(plainPath);
                if (pattern.kind() == RoutePathPattern.Kind.PREFIX) {
                    staticPrefixByPath.computeIfAbsent(plainPath, ignored -> new ArrayList<>()).add(compiled);
                } else {
                    staticExactByPath.computeIfAbsent(plainPath, ignored -> new ArrayList<>()).add(compiled);
                }
            } else {
                RoutePathPattern.Segment firstSeg = pattern.segments().get(0);
                if (firstSeg.isStatic()) {
                    dynamicByFirstSeg.computeIfAbsent(firstSeg.text(), ignored -> new ArrayList<>()).add(compiled);
                } else {
                    dynamicOpenFirstSeg.add(compiled);
                }
            }
        }
        Node frozenRoot = freeze(builderRoot, EMPTY_SEGMENTS);
        Map<String, StaticFastEntry> fastPath = buildStaticFastPath(
                staticPaths, staticExactByPath, staticPrefixByPath, dynamicByFirstSeg, dynamicOpenFirstSeg);
        return new RadixRouteTree(frozenRoot, count, maxParams, anyHostRestriction, fastPath);
    }

    /** @return 已索引的路由数量 */
    public int size() {
        return routeCount;
    }

    /** @return 路由表中是否存在任何包含 Host 维度限制的路由 */
    public boolean hasHostRestriction() {
        return hasAnyHostRestriction;
    }

    /**
     * 按多维条件匹配最优路由，未命中时返回 {@code null}。
     */
    public RouteMatchResult match(RouteMatchRequest request) {
        if (request == null || routeCount == 0) {
            return null;
        }
        String path = request.path();
        if (path == null || path.isEmpty() || path.charAt(0) != '/') {
            return null;
        }
        int methodBit = CompiledRoute.methodBit(request.method());
        String normalizedHost = hasAnyHostRestriction ? CompiledRoute.normalizeRequestHost(request.host()) : null;
        return matchInternal(path, request.method(), methodBit, normalizedHost, request, null);
    }

    /**
     * 零闭包多维匹配重载：直接读取 {@link RequestContext}，无 Host 限制时跳过 Host 头读取与规范化，
     * 无条件路由时不构造 {@link RouteMatchRequest} 与方法引用 Lambda。
     */
    public RouteMatchResult match(String path, String method, RequestContext context) {
        if (routeCount == 0 || path == null || path.isEmpty() || path.charAt(0) != '/') {
            return null;
        }
        int methodBit = CompiledRoute.methodBit(method);
        String normalizedHost = hasAnyHostRestriction && context != null
                ? CompiledRoute.normalizeRequestHost(context.requestHeader(HOST_HEADER))
                : null;
        return matchInternal(path, method, methodBit, normalizedHost, null, context);
    }

    private RouteMatchResult matchInternal(
            String path,
            String method,
            int methodBit,
            String normalizedHost,
            RouteMatchRequest existingRequest,
            RequestContext context) {
        RouteMatchRequest conditionRequest = existingRequest;
        if (staticFastPath != null) {
            StaticFastEntry entry = staticFastPath.get(path);
            if (entry != null) {
                CompiledRoute[] candidates = entry.candidates;
                for (int i = 0; i < candidates.length; i++) {
                    CompiledRoute candidate = candidates[i];
                    if (hasConditions(candidate) && conditionRequest == null) {
                        conditionRequest = buildConditionRequest(path, method, context);
                    }
                    if (candidate.matchesDimensions(conditionRequest, methodBit, normalizedHost)) {
                        return entry.results[i];
                    }
                }
                if (entry.exhaustive) {
                    return null;
                }
            }
        }

        SearchState state = new SearchState(
                conditionRequest, context, path, method, methodBit, normalizedHost, maxParamDepth);

        int pathLen = path.length();
        if (pathLen == 1) {
            // 根路径 "/"：精确 =/、前缀 / 与通配 /*name 均在根节点裁决
            state.tryCandidates(root.exactRoutes, 0, -1);
            state.tryCandidates(root.prefixRoutes, 0, -1);
            state.tryCandidates(root.wildcardRoutes, 0, 1);
            return state.buildResult();
        }

        state.tryCandidates(root.prefixRoutes, 0, -1);
        state.tryCandidates(root.wildcardRoutes, 0, 1);
        descend(root, path, pathLen, 1, 0, state);
        return state.buildResult();
    }

    private static boolean hasConditions(CompiledRoute candidate) {
        Object[] conditions = candidate.conditions;
        return conditions.length > 0;
    }

    private static RouteMatchRequest buildConditionRequest(String path, String method, RequestContext context) {
        if (context == null) {
            return RouteMatchRequest.ofPath(path);
        }
        return new RouteMatchRequest(path, method, null, context::requestHeader, context::queryParam);
    }

    private static Map<String, StaticFastEntry> buildStaticFastPath(
            Set<String> staticPaths,
            Map<String, List<CompiledRoute>> staticExactByPath,
            Map<String, List<CompiledRoute>> staticPrefixByPath,
            Map<String, List<CompiledRoute>> dynamicByFirstSeg,
            List<CompiledRoute> dynamicOpenFirstSeg) {
        if (staticPaths.isEmpty()) {
            return null;
        }
        Map<String, StaticFastEntry> fastPath = new HashMap<>(staticPaths.size() * 2);
        for (String path : staticPaths) {
            List<CompiledRoute> staticCandidates = collectStaticCandidates(
                    path, staticExactByPath, staticPrefixByPath);
            if (staticCandidates.isEmpty()) {
                continue;
            }
            staticCandidates.sort(CompiledRoute.DESCENDING_SPECIFICITY);
            CompiledRoute bestDynamic = findBestDynamicMatch(path, dynamicByFirstSeg, dynamicOpenFirstSeg);
            if (bestDynamic == null) {
                fastPath.put(path, StaticFastEntry.of(staticCandidates, staticCandidates.size(), true));
            } else {
                int dominatingCount = 0;
                while (dominatingCount < staticCandidates.size()
                        && staticCandidates.get(dominatingCount).beats(bestDynamic)) {
                    dominatingCount++;
                }
                if (dominatingCount > 0) {
                    fastPath.put(path, StaticFastEntry.of(staticCandidates, dominatingCount, false));
                }
            }
        }
        return fastPath.isEmpty() ? null : fastPath;
    }

    private static List<CompiledRoute> collectStaticCandidates(
            String path,
            Map<String, List<CompiledRoute>> staticExactByPath,
            Map<String, List<CompiledRoute>> staticPrefixByPath) {
        List<CompiledRoute> collected = new ArrayList<>();
        List<CompiledRoute> exact = staticExactByPath.get(path);
        if (exact != null) {
            collected.addAll(exact);
        }
        List<CompiledRoute> selfPrefix = staticPrefixByPath.get(path);
        if (selfPrefix != null) {
            collected.addAll(selfPrefix);
        }
        if (!"/".equals(path)) {
            List<CompiledRoute> rootPrefix = staticPrefixByPath.get("/");
            if (rootPrefix != null) {
                collected.addAll(rootPrefix);
            }
            int slash = path.indexOf('/', 1);
            while (slash > 0) {
                List<CompiledRoute> ancestor = staticPrefixByPath.get(path.substring(0, slash));
                if (ancestor != null) {
                    collected.addAll(ancestor);
                }
                slash = path.indexOf('/', slash + 1);
            }
        }
        return collected;
    }

    private static CompiledRoute findBestDynamicMatch(
            String path,
            Map<String, List<CompiledRoute>> dynamicByFirstSeg,
            List<CompiledRoute> dynamicOpenFirstSeg) {
        if (dynamicByFirstSeg.isEmpty() && dynamicOpenFirstSeg.isEmpty()) {
            return null;
        }
        String[] pathSegs = splitNormalizedStaticSegments(path);
        CompiledRoute best = null;
        for (CompiledRoute dyn : dynamicOpenFirstSeg) {
            if (canDynamicMatchStaticPath(dyn.pattern, pathSegs) && (best == null || dyn.beats(best))) {
                best = dyn;
            }
        }
        if (pathSegs.length > 0) {
            List<CompiledRoute> keyed = dynamicByFirstSeg.get(pathSegs[0]);
            if (keyed != null) {
                for (CompiledRoute dyn : keyed) {
                    if (canDynamicMatchStaticPath(dyn.pattern, pathSegs) && (best == null || dyn.beats(best))) {
                        best = dyn;
                    }
                }
            }
        }
        return best;
    }

    private static String[] splitNormalizedStaticSegments(String path) {
        if ("/".equals(path)) {
            return EMPTY_SEGMENTS;
        }
        List<String> segs = new ArrayList<>(4);
        int start = 1;
        int len = path.length();
        while (start < len) {
            int slash = path.indexOf('/', start);
            int end = slash < 0 ? len : slash;
            segs.add(path.substring(start, end));
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return segs.toArray(String[]::new);
    }

    private static boolean canDynamicMatchStaticPath(RoutePathPattern pattern, String[] pathSegs) {
        List<RoutePathPattern.Segment> segments = pattern.segments();
        int segCount = segments.size();
        for (int i = 0; i < segCount; i++) {
            RoutePathPattern.Segment seg = segments.get(i);
            if (seg.wildcard()) {
                // 根通配 /*name 匹配 "/" 与任意路径；非根通配 /a/*name 需在最后一段前有 "/"，即静态路径段数 > i。
                return i == 0 || pathSegs.length > i;
            }
            if (i >= pathSegs.length) {
                return false;
            }
            if (!seg.param() && !seg.text().equals(pathSegs[i])) {
                return false;
            }
        }
        return pathSegs.length == segCount;
    }

    private static void insert(BuilderNode root, CompiledRoute compiled) {
        RoutePathPattern pattern = compiled.pattern;
        BuilderNode cursor = root;
        List<RoutePathPattern.Segment> segments = pattern.segments();
        for (RoutePathPattern.Segment seg : segments) {
            if (seg.wildcard()) {
                cursor.wildcardRoutes.add(compiled);
                return;
            }
            if (seg.param()) {
                if (cursor.paramChild == null) {
                    cursor.paramChild = new BuilderNode();
                }
                cursor = cursor.paramChild;
            } else {
                cursor = cursor.staticChildren.computeIfAbsent(seg.text(), ignored -> new BuilderNode());
            }
        }
        if (pattern.kind() == RoutePathPattern.Kind.PREFIX) {
            cursor.prefixRoutes.add(compiled);
        } else {
            cursor.exactRoutes.add(compiled);
        }
    }

    /**
     * 将构建节点冻结为不可变节点，并对无分叉、无挂载路由的静态子链执行路径压缩。
     */
    private static Node freeze(BuilderNode builder, String[] edgeSegments) {
        Map<String, Node> frozenChildren = null;
        String[] smallKeys = null;
        Node[] smallNodes = null;
        int childCount = builder.staticChildren.size();
        if (childCount > 0 && childCount <= SMALL_CHILD_THRESHOLD) {
            smallKeys = new String[childCount];
            smallNodes = new Node[childCount];
            int idx = 0;
            for (Map.Entry<String, BuilderNode> entry : builder.staticChildren.entrySet()) {
                smallKeys[idx] = entry.getKey();
                smallNodes[idx] = freezeStaticChild(entry.getKey(), entry.getValue());
                idx++;
            }
        } else if (childCount > SMALL_CHILD_THRESHOLD) {
            Map<String, Node> map = new HashMap<>(childCount * 2);
            for (Map.Entry<String, BuilderNode> entry : builder.staticChildren.entrySet()) {
                map.put(entry.getKey(), freezeStaticChild(entry.getKey(), entry.getValue()));
            }
            frozenChildren = map;
        }
        Node frozenParam = builder.paramChild == null ? null : freeze(builder.paramChild, EMPTY_SEGMENTS);
        return new Node(
                edgeSegments,
                smallKeys,
                smallNodes,
                frozenChildren,
                frozenParam,
                freezeRoutes(builder.exactRoutes),
                freezeRoutes(builder.prefixRoutes),
                freezeRoutes(builder.wildcardRoutes));
    }

    private static Node freezeStaticChild(String firstSegment, BuilderNode firstNode) {
        List<String> chain = new ArrayList<>();
        chain.add(firstSegment);
        BuilderNode current = firstNode;
        while (current.isCompressibleStaticLink()) {
            Map.Entry<String, BuilderNode> only = current.staticChildren.entrySet().iterator().next();
            chain.add(only.getKey());
            current = only.getValue();
        }
        return freeze(current, chain.toArray(String[]::new));
    }

    private static CompiledRoute[] freezeRoutes(List<CompiledRoute> list) {
        if (list.isEmpty()) {
            return EMPTY_ROUTES;
        }
        CompiledRoute[] array = list.toArray(CompiledRoute[]::new);
        Arrays.sort(array, CompiledRoute.DESCENDING_SPECIFICITY);
        return array;
    }

    /**
     * 沿段边界直接扫描 {@code path}：先走静态子节点（含压缩边零分配校验），再走参数子节点。
     */
    private static void descend(
            Node node,
            String path,
            int pathLen,
            int segStart,
            int paramDepth,
            SearchState state) {
        if (segStart >= pathLen) {
            return;
        }
        int slash = path.indexOf('/', segStart);
        int segEnd = slash < 0 ? pathLen : slash;
        if (segEnd == segStart) {
            // 空路径段（如 /api//users）不匹配静态段与 :param 段，但祖先节点的 prefix/wildcard 已评估完毕
            return;
        }

        Node child = node.findStaticChild(path, segStart, segEnd, segEnd - segStart);
        if (child != null) {
            matchCompressedStaticEdge(child, path, pathLen, segEnd, slash, paramDepth, state);
        }

        if (node.paramChild != null) {
            Node paramNode = node.paramChild;
            state.pushParam(paramDepth, segStart, segEnd);
            int nextParamDepth = paramDepth + 1;
            if (slash < 0) {
                state.tryCandidates(paramNode.exactRoutes, nextParamDepth, -1);
            } else {
                state.tryCandidates(paramNode.wildcardRoutes, nextParamDepth, slash + 1);
                if (slash + 1 < pathLen) {
                    descend(paramNode, path, pathLen, slash + 1, nextParamDepth, state);
                }
            }
        }
    }

    /**
     * 匹配可能包含多段压缩边的静态子节点：首段已命中，后续段直接用 {@code regionMatches} 零分配比对。
     */
    private static void matchCompressedStaticEdge(
            Node child,
            String path,
            int pathLen,
            int firstSegEnd,
            int firstSlash,
            int paramDepth,
            SearchState state) {
        String[] edge = child.edgeSegments;
        int curEnd = firstSegEnd;
        int curSlash = firstSlash;
        for (int i = 1; i < edge.length; i++) {
            if (curSlash < 0) {
                return;
            }
            int nextStart = curSlash + 1;
            if (nextStart >= pathLen) {
                return;
            }
            int nextSlash = path.indexOf('/', nextStart);
            int nextEnd = nextSlash < 0 ? pathLen : nextSlash;
            String expected = edge[i];
            int segLen = nextEnd - nextStart;
            if (segLen != expected.length() || !path.regionMatches(nextStart, expected, 0, segLen)) {
                return;
            }
            curEnd = nextEnd;
            curSlash = nextSlash;
        }

        state.tryCandidates(child.prefixRoutes, paramDepth, -1);
        if (curSlash < 0) {
            state.tryCandidates(child.exactRoutes, paramDepth, -1);
        } else {
            state.tryCandidates(child.wildcardRoutes, paramDepth, curSlash + 1);
            if (curSlash + 1 < pathLen && curEnd < pathLen) {
                descend(child, path, pathLen, curSlash + 1, paramDepth, state);
            }
        }
    }

    /** 静态路径 O(1) 快路径条目：候选路由按特异性降序排列，预分配零捕获结果避免每请求对象创建。 */
    private static final class StaticFastEntry {
        final CompiledRoute[] candidates;
        final RouteMatchResult[] results;
        final boolean exhaustive;

        private StaticFastEntry(CompiledRoute[] candidates, RouteMatchResult[] results, boolean exhaustive) {
            this.candidates = candidates;
            this.results = results;
            this.exhaustive = exhaustive;
        }

        static StaticFastEntry of(List<CompiledRoute> sorted, int count, boolean exhaustive) {
            CompiledRoute[] candidates = new CompiledRoute[count];
            RouteMatchResult[] results = new RouteMatchResult[count];
            for (int i = 0; i < count; i++) {
                CompiledRoute compiled = sorted.get(i);
                candidates[i] = compiled;
                results[i] = RouteMatchResult.of(compiled.route);
            }
            return new StaticFastEntry(candidates, results, exhaustive);
        }
    }

    /** 仅在构树阶段使用的可变节点。 */
    private static final class BuilderNode {
        final Map<String, BuilderNode> staticChildren = new HashMap<>();
        BuilderNode paramChild;
        final List<CompiledRoute> exactRoutes = new ArrayList<>();
        final List<CompiledRoute> prefixRoutes = new ArrayList<>();
        final List<CompiledRoute> wildcardRoutes = new ArrayList<>();

        boolean isCompressibleStaticLink() {
            return staticChildren.size() == 1
                    && paramChild == null
                    && exactRoutes.isEmpty()
                    && prefixRoutes.isEmpty()
                    && wildcardRoutes.isEmpty();
        }
    }

    /** 冻结后的不可变基数树节点。 */
    private static final class Node {
        final String[] edgeSegments;
        final String[] smallChildKeys;
        final Node[] smallChildNodes;
        final Map<String, Node> staticChildren;
        final Node paramChild;
        final CompiledRoute[] exactRoutes;
        final CompiledRoute[] prefixRoutes;
        final CompiledRoute[] wildcardRoutes;

        Node(
                String[] edgeSegments,
                String[] smallChildKeys,
                Node[] smallChildNodes,
                Map<String, Node> staticChildren,
                Node paramChild,
                CompiledRoute[] exactRoutes,
                CompiledRoute[] prefixRoutes,
                CompiledRoute[] wildcardRoutes) {
            this.edgeSegments = edgeSegments;
            this.smallChildKeys = smallChildKeys;
            this.smallChildNodes = smallChildNodes;
            this.staticChildren = staticChildren;
            this.paramChild = paramChild;
            this.exactRoutes = exactRoutes;
            this.prefixRoutes = prefixRoutes;
            this.wildcardRoutes = wildcardRoutes;
        }

        Node findStaticChild(String path, int segStart, int segEnd, int segLen) {
            if (smallChildKeys != null) {
                for (int i = 0; i < smallChildKeys.length; i++) {
                    String key = smallChildKeys[i];
                    if (key.length() == segLen && path.regionMatches(segStart, key, 0, segLen)) {
                        return smallChildNodes[i];
                    }
                }
                return null;
            }
            if (staticChildren != null) {
                return staticChildren.get(path.substring(segStart, segEnd));
            }
            return null;
        }

        static Node empty() {
            return new Node(EMPTY_SEGMENTS, null, null, null, null, EMPTY_ROUTES, EMPTY_ROUTES, EMPTY_ROUTES);
        }
    }

    /**
     * 单次查询的栈式状态：仅在命中更优路由时才保存参数段偏移，最终只为唯一胜出路由构造 {@code pathParams}。
     */
    private static final class SearchState {
        private RouteMatchRequest request;
        private final RequestContext context;
        private final String path;
        private final String method;
        private final int methodBit;
        private final String normalizedHost;
        private final int[] curParamStarts;
        private final int[] curParamEnds;
        private int[] bestParamStarts;
        private int[] bestParamEnds;
        private int bestWildcardStart = -1;
        private CompiledRoute best;

        SearchState(
                RouteMatchRequest request,
                RequestContext context,
                String path,
                String method,
                int methodBit,
                String normalizedHost,
                int maxParamDepth) {
            this.request = request;
            this.context = context;
            this.path = path;
            this.method = method;
            this.methodBit = methodBit;
            this.normalizedHost = normalizedHost;
            if (maxParamDepth > 0) {
                this.curParamStarts = new int[maxParamDepth];
                this.curParamEnds = new int[maxParamDepth];
            } else {
                this.curParamStarts = null;
                this.curParamEnds = null;
            }
        }

        void pushParam(int depth, int start, int end) {
            curParamStarts[depth] = start;
            curParamEnds[depth] = end;
        }

        void tryCandidates(CompiledRoute[] candidates, int paramDepth, int wildcardStart) {
            if (candidates.length == 0) {
                return;
            }
            for (CompiledRoute candidate : candidates) {
                // 候选数组已按特异性降序排列，首条不优于当前最佳即可整组剪枝
                if (best != null && !candidate.beats(best)) {
                    break;
                }
                if (hasConditions(candidate) && request == null) {
                    request = buildConditionRequest(path, method, context);
                }
                if (candidate.matchesDimensions(request, methodBit, normalizedHost)) {
                    recordBest(candidate, paramDepth, wildcardStart);
                    break;
                }
            }
        }

        private void recordBest(CompiledRoute candidate, int paramDepth, int wildcardStart) {
            best = candidate;
            bestWildcardStart = wildcardStart;
            if (paramDepth > 0) {
                if (bestParamStarts == null || bestParamStarts.length < paramDepth) {
                    bestParamStarts = new int[paramDepth];
                    bestParamEnds = new int[paramDepth];
                }
                System.arraycopy(curParamStarts, 0, bestParamStarts, 0, paramDepth);
                System.arraycopy(curParamEnds, 0, bestParamEnds, 0, paramDepth);
            }
        }

        RouteMatchResult buildResult() {
            if (best == null) {
                return null;
            }
            int paramCount = best.paramNames.length;
            boolean captureWildcard = best.hasNamedWildcard && bestWildcardStart >= 0;
            if (paramCount == 0 && !captureWildcard) {
                return RouteMatchResult.of(best.route);
            }
            int total = paramCount + (captureWildcard ? 1 : 0);
            if (total == 1) {
                if (paramCount == 1) {
                    return new RouteMatchResult(
                            best.route,
                            Map.of(best.paramNames[0], path.substring(bestParamStarts[0], bestParamEnds[0])));
                }
                return new RouteMatchResult(
                        best.route,
                        Map.of(best.wildcardName, path.substring(bestWildcardStart)));
            }
            if (total == 2) {
                String k1 = best.paramNames[0];
                String v1 = path.substring(bestParamStarts[0], bestParamEnds[0]);
                String k2 = captureWildcard ? best.wildcardName : best.paramNames[1];
                String v2 = captureWildcard
                        ? path.substring(bestWildcardStart)
                        : path.substring(bestParamStarts[1], bestParamEnds[1]);
                return new RouteMatchResult(best.route, Map.of(k1, v1, k2, v2));
            }
            Map<String, String> params = new LinkedHashMap<>(total * 2);
            for (int i = 0; i < paramCount; i++) {
                params.put(best.paramNames[i], path.substring(bestParamStarts[i], bestParamEnds[i]));
            }
            if (captureWildcard) {
                params.put(best.wildcardName, path.substring(bestWildcardStart));
            }
            return new RouteMatchResult(best.route, Collections.unmodifiableMap(params));
        }
    }
}
