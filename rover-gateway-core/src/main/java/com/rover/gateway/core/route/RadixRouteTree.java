package com.rover.gateway.core.route;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零依赖压缩段基数树（Compressed Segment Radix Tree，灵感源自 APISIX {@code lua-resty-radixtree}）。
 *
 * <p>构建期一次性完成：
 * <ol>
 *   <li>将路径按段插入临时构树节点，并预编译每条路由的方法位掩码、Host 匹配器与正则/集合条件；</li>
 *   <li>压缩单分支无路由挂载的静态段链（Radix Path Compression），减少树深与哈希查找次数；</li>
 *   <li>将每个节点的候选数组按特异性降序冻结为不可变结构，运行期无锁并发安全。</li>
 * </ol>
 *
 * <p>查询期复杂度为 {@code O(路径段深度)}，不使用 {@code String.split} 或运行期正则编译，
 * 无路径参数捕获时零分配返回 {@link Map#of()}。
 */
public final class RadixRouteTree {

    private static final CompiledRoute[] EMPTY_ROUTES = new CompiledRoute[0];
    private static final String[] EMPTY_SEGMENTS = new String[0];

    private final Node root;
    private final int routeCount;
    private final int maxParamDepth;

    private RadixRouteTree(Node root, int routeCount, int maxParamDepth) {
        this.root = root;
        this.routeCount = routeCount;
        this.maxParamDepth = maxParamDepth;
    }

    /** 根据路由列表构建不可变压缩基数树。 */
    public static RadixRouteTree build(List<RouteConfig> routes) {
        if (routes == null || routes.isEmpty()) {
            return new RadixRouteTree(Node.empty(), 0, 0);
        }
        BuilderNode builderRoot = new BuilderNode();
        int count = 0;
        int maxParams = 0;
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
        }
        Node frozenRoot = freeze(builderRoot, EMPTY_SEGMENTS);
        return new RadixRouteTree(frozenRoot, count, maxParams);
    }

    /** @return 已索引的路由数量 */
    public int size() {
        return routeCount;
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
        String normalizedHost = CompiledRoute.normalizeRequestHost(request.host());
        SearchState state = new SearchState(request, path, methodBit, normalizedHost, maxParamDepth);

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
        Map<String, Node> frozenChildren;
        if (builder.staticChildren.isEmpty()) {
            frozenChildren = null;
        } else {
            Map<String, Node> map = new HashMap<>(builder.staticChildren.size() * 2);
            for (Map.Entry<String, BuilderNode> entry : builder.staticChildren.entrySet()) {
                List<String> chain = new ArrayList<>();
                chain.add(entry.getKey());
                BuilderNode current = entry.getValue();
                while (current.isCompressibleStaticLink()) {
                    Map.Entry<String, BuilderNode> only = current.staticChildren.entrySet().iterator().next();
                    chain.add(only.getKey());
                    current = only.getValue();
                }
                map.put(entry.getKey(), freeze(current, chain.toArray(String[]::new)));
            }
            frozenChildren = map;
        }
        Node frozenParam = builder.paramChild == null ? null : freeze(builder.paramChild, EMPTY_SEGMENTS);
        return new Node(
                edgeSegments,
                frozenChildren,
                frozenParam,
                freezeRoutes(builder.exactRoutes),
                freezeRoutes(builder.prefixRoutes),
                freezeRoutes(builder.wildcardRoutes));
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

        if (node.staticChildren != null) {
            String firstSeg = path.substring(segStart, segEnd);
            Node child = node.staticChildren.get(firstSeg);
            if (child != null) {
                matchCompressedStaticEdge(child, path, pathLen, segEnd, slash, paramDepth, state);
            }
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
     * 匹配可能包含多段压缩边的静态子节点：首段已通过 HashMap 命中，后续段直接用 {@code regionMatches} 零分配比对。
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
        final Map<String, Node> staticChildren;
        final Node paramChild;
        final CompiledRoute[] exactRoutes;
        final CompiledRoute[] prefixRoutes;
        final CompiledRoute[] wildcardRoutes;

        Node(
                String[] edgeSegments,
                Map<String, Node> staticChildren,
                Node paramChild,
                CompiledRoute[] exactRoutes,
                CompiledRoute[] prefixRoutes,
                CompiledRoute[] wildcardRoutes) {
            this.edgeSegments = edgeSegments;
            this.staticChildren = staticChildren;
            this.paramChild = paramChild;
            this.exactRoutes = exactRoutes;
            this.prefixRoutes = prefixRoutes;
            this.wildcardRoutes = wildcardRoutes;
        }

        static Node empty() {
            return new Node(EMPTY_SEGMENTS, null, null, EMPTY_ROUTES, EMPTY_ROUTES, EMPTY_ROUTES);
        }
    }

    /**
     * 单次查询的栈式状态：仅在命中更优路由时才保存参数段偏移，最终只为唯一胜出路由构造 {@code pathParams}。
     */
    private static final class SearchState {
        private final RouteMatchRequest request;
        private final String path;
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
                String path,
                int methodBit,
                String normalizedHost,
                int maxParamDepth) {
            this.request = request;
            this.path = path;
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
