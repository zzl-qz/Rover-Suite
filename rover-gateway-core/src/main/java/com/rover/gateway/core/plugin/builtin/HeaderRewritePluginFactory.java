package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 内置请求头与 URI 改写插件（{@code header-rewrite}）：编译期预打包为不可变 {@link AsciiString} 数组与预编译正则，
 * 热路径直接复用 Netty {@link HttpHeaders} 缓存哈希改写请求头与转发 URI，零 Map 迭代器与冗余字符串分配。
 */
public final class HeaderRewritePluginFactory implements RoutePluginFactory {

    public static final String NAME = "header-rewrite";
    public static final int DEFAULT_PRIORITY = 400;

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final AsciiString[] EMPTY_ASCII = new AsciiString[0];
    private static final CharSequence[] EMPTY_CHAR_SEQUENCES = new CharSequence[0];
    private static final int URI_REWRITE_CACHE_SIZE = 128;
    private static final int URI_REWRITE_CACHE_MASK = URI_REWRITE_CACHE_SIZE - 1;
    private static final int MAX_CACHED_REWRITE_URI_LENGTH = 256;
    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "在转发上游前改写请求头（set/add/remove）及请求路径（前缀替换或正则改写）",
            RoutePluginConstants.SOURCE_BUILTIN);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        Map<String, String> setMap = PluginConfigReader.stringMap(config, "set");
        Map<String, String> addMap = PluginConfigReader.stringMap(config, "add");
        List<String> removeList = PluginConfigReader.stringList(config, "remove");

        HeaderPairs setPairs = compilePairs(setMap, "set");
        HeaderPairs addPairs = compilePairs(addMap, "add");
        RemovalHeaders removeHeaders = compileRemovals(removeList);
        PrefixRule prefixRule = parseUriPrefix(config);
        RegexRule regexRule = parseRegexUri(config);

        if (setPairs.names.length == 0
                && addPairs.names.length == 0
                && removeHeaders.names.length == 0
                && prefixRule == null
                && regexRule == null) {
            return (context, chain) -> chain.doFilter(context);
        }
        return new HeaderRewritePlugin(
                setPairs.names,
                setPairs.values,
                setPairs.asciiNames,
                setPairs.compiledValues,
                addPairs.names,
                addPairs.values,
                addPairs.asciiNames,
                addPairs.compiledValues,
                removeHeaders.names,
                removeHeaders.asciiNames,
                prefixRule == null ? null : prefixRule.from,
                prefixRule == null ? null : prefixRule.to,
                regexRule == null ? null : regexRule.pattern,
                regexRule == null ? null : regexRule.replacement);
    }

    private static HeaderPairs compilePairs(Map<String, String> source, String field) {
        if (source.isEmpty()) {
            return new HeaderPairs(EMPTY_STRINGS, EMPTY_STRINGS, EMPTY_ASCII, EMPTY_CHAR_SEQUENCES);
        }
        int size = source.size();
        String[] names = new String[size];
        String[] values = new String[size];
        AsciiString[] asciiNames = new AsciiString[size];
        CharSequence[] compiledValues = new CharSequence[size];
        int idx = 0;
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String name = BuiltinPluginSupport.validateHeaderName(entry.getKey(), field);
            String value = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), field);
            names[idx] = name;
            values[idx] = value;
            asciiNames[idx] = AsciiString.cached(name);
            compiledValues[idx] = toCompiledHeaderValue(value);
            idx++;
        }
        return new HeaderPairs(names, values, asciiNames, compiledValues);
    }

    private static RemovalHeaders compileRemovals(List<String> removeList) {
        if (removeList.isEmpty()) {
            return new RemovalHeaders(EMPTY_STRINGS, EMPTY_ASCII);
        }
        int size = removeList.size();
        String[] names = new String[size];
        AsciiString[] asciiNames = new AsciiString[size];
        for (int i = 0; i < size; i++) {
            String name = BuiltinPluginSupport.validateHeaderName(removeList.get(i), "remove");
            names[i] = name;
            asciiNames[i] = AsciiString.cached(name);
        }
        return new RemovalHeaders(names, asciiNames);
    }

    static CharSequence compileHeaderValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) >= 0x80) {
                return value;
            }
        }
        return AsciiString.cached(value);
    }

    private static CharSequence toCompiledHeaderValue(String value) {
        return compileHeaderValue(value);
    }

    private static PrefixRule parseUriPrefix(Map<String, Object> config) {
        Object raw = config == null ? null : config.get("uriPrefix");
        if (raw == null) {
            return null;
        }
        String from;
        String to;
        if (raw instanceof Collection<?> items) {
            Checks.isTrue(items.size() == 2, () -> new IllegalArgumentException("配置项 'uriPrefix' 列表必须恰好包含 2 个元素 [from, to]"));
            Iterator<?> it = items.iterator();
            Object first = it.next();
            Object second = it.next();
            if (!(first instanceof String f) || !(second instanceof String t)) {
                throw new IllegalArgumentException("配置项 'uriPrefix' 的元素必须为字符串");
            }
            from = f;
            to = t;
        } else if (raw instanceof Map<?, ?> map) {
            Object fromObj = map.get("from");
            Object toObj = map.get("to");
            if (!(fromObj instanceof String f)) {
                throw new IllegalArgumentException("配置项 'uriPrefix.from' 必须为非空字符串");
            }
            if (toObj != null && !(toObj instanceof String)) {
                throw new IllegalArgumentException("配置项 'uriPrefix.to' 必须为字符串");
            }
            from = f;
            to = toObj == null ? "" : (String) toObj;
        } else {
            throw new IllegalArgumentException("配置项 'uriPrefix' 必须为 [from, to] 列表或 {from, to} 对象");
        }
        String validatedFrom = Checks.isNotBlank(from, () -> new IllegalArgumentException("配置项 'uriPrefix' 的源前缀不能为空"));
        String validatedTo = BuiltinPluginSupport.validateHeaderValue(to, "uriPrefix");
        return new PrefixRule(validatedFrom, validatedTo);
    }

    private static RegexRule parseRegexUri(Map<String, Object> config) {
        Object raw = config == null ? null : config.get("regexUri");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Collection<?> items) || items.size() != 2) {
            throw new IllegalArgumentException("配置项 'regexUri' 必须为包含 2 个元素的列表 [pattern, replacement]");
        }
        Iterator<?> it = items.iterator();
        Object first = it.next();
        Object second = it.next();
        if (!(first instanceof String patternText) || patternText.isBlank()) {
            throw new IllegalArgumentException("配置项 'regexUri' 的正则表达式不能为空");
        }
        if (!(second instanceof String replacement)) {
            throw new IllegalArgumentException("配置项 'regexUri' 的替换模板必须为字符串");
        }
        BuiltinPluginSupport.validateHeaderValue(replacement, "regexUri");
        Pattern compiled;
        try {
            compiled = Pattern.compile(patternText);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException("配置项 'regexUri' 正则表达式语法非法: " + patternText, ex);
        }
        validateRegexReplacement(compiled, patternText, replacement);
        return new RegexRule(compiled, replacement);
    }

    /** 编译期校验正则替换模板语法与捕获组引用，避免非法模板在热路径抛运行时异常。 */
    private static void validateRegexReplacement(Pattern pattern, String patternText, String replacement) {
        int groupCount = pattern.matcher("").groupCount();
        Set<String> namedGroups = null;
        int len = replacement.length();
        int i = 0;
        while (i < len) {
            char ch = replacement.charAt(i);
            if (ch == '\\') {
                if (i + 1 >= len) {
                    throw new IllegalArgumentException("配置项 'regexUri' 的替换模板不能以单独反斜杠结尾: " + replacement);
                }
                i += 2;
                continue;
            }
            if (ch != '$') {
                i++;
                continue;
            }
            i++;
            if (i >= len) {
                throw new IllegalArgumentException("配置项 'regexUri' 的替换模板包含未闭合的捕获组引用 '$': " + replacement);
            }
            char next = replacement.charAt(i);
            if (next == '{') {
                int closeIdx = replacement.indexOf('}', i + 1);
                if (closeIdx < 0) {
                    throw new IllegalArgumentException("配置项 'regexUri' 的替换模板包含未闭合的命名捕获组引用: " + replacement);
                }
                String groupName = replacement.substring(i + 1, closeIdx);
                validateNamedGroupName(groupName, replacement);
                if (namedGroups == null) {
                    namedGroups = extractNamedGroups(patternText);
                }
                if (!namedGroups.contains(groupName)) {
                    throw new IllegalArgumentException(
                            "配置项 'regexUri' 的替换模板引用了不存在的命名捕获组 '${" + groupName + "}'");
                }
                i = closeIdx + 1;
                continue;
            }
            if (next < '0' || next > '9') {
                throw new IllegalArgumentException("配置项 'regexUri' 的替换模板包含非法捕获组引用: " + replacement);
            }
            int refNum = next - '0';
            if (refNum > groupCount) {
                throw new IllegalArgumentException(
                        "配置项 'regexUri' 的替换模板引用了越界捕获组 '$" + refNum
                                + "'（正则仅有 " + groupCount + " 个捕获组）");
            }
            i++;
            while (i < len) {
                char digit = replacement.charAt(i);
                if (digit < '0' || digit > '9') {
                    break;
                }
                int expanded = refNum * 10 + (digit - '0');
                if (expanded > groupCount) {
                    break;
                }
                refNum = expanded;
                i++;
            }
        }
    }

    private static void validateNamedGroupName(String name, String replacement) {
        if (name.isEmpty() || !isAsciiLetter(name.charAt(0))) {
            throw new IllegalArgumentException("配置项 'regexUri' 的命名捕获组名称非法: " + replacement);
        }
        for (int i = 1; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (!isAsciiLetter(ch) && (ch < '0' || ch > '9')) {
                throw new IllegalArgumentException("配置项 'regexUri' 的命名捕获组名称非法: " + replacement);
            }
        }
    }

    private static Set<String> extractNamedGroups(String patternText) {
        Set<String> names = new HashSet<>();
        int len = patternText.length();
        boolean inCharClass = false;
        for (int i = 0; i < len; i++) {
            char ch = patternText.charAt(i);
            if (ch == '\\') {
                i++;
                continue;
            }
            if (ch == '[') {
                inCharClass = true;
                continue;
            }
            if (ch == ']') {
                inCharClass = false;
                continue;
            }
            if (!inCharClass
                    && ch == '('
                    && i + 3 < len
                    && patternText.charAt(i + 1) == '?'
                    && patternText.charAt(i + 2) == '<') {
                char first = patternText.charAt(i + 3);
                if (isAsciiLetter(first)) {
                    int end = patternText.indexOf('>', i + 3);
                    if (end > i + 3) {
                        names.add(patternText.substring(i + 3, end));
                        i = end;
                    }
                }
            }
        }
        return names;
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    private record HeaderPairs(
            String[] names,
            String[] values,
            AsciiString[] asciiNames,
            CharSequence[] compiledValues) {
    }

    private record RemovalHeaders(String[] names, AsciiString[] asciiNames) {
    }

    private record PrefixRule(String from, String to) {
    }

    private record RegexRule(Pattern pattern, String replacement) {
    }

    private static final class HeaderRewritePlugin implements RoutePlugin {

        private final String[] setNames;
        private final String[] setValues;
        private final AsciiString[] setNamesAscii;
        private final CharSequence[] setValuesCompiled;
        private final String[] addNames;
        private final String[] addValues;
        private final AsciiString[] addNamesAscii;
        private final CharSequence[] addValuesCompiled;
        private final String[] removeNames;
        private final AsciiString[] removeNamesAscii;
        private final String uriPrefixFrom;
        private final String uriPrefixTo;
        private final Pattern regexPattern;
        private final String regexReplacement;
        private final UriRewriteEntry[] uriRewriteCache;

        private HeaderRewritePlugin(
                String[] setNames,
                String[] setValues,
                AsciiString[] setNamesAscii,
                CharSequence[] setValuesCompiled,
                String[] addNames,
                String[] addValues,
                AsciiString[] addNamesAscii,
                CharSequence[] addValuesCompiled,
                String[] removeNames,
                AsciiString[] removeNamesAscii,
                String uriPrefixFrom,
                String uriPrefixTo,
                Pattern regexPattern,
                String regexReplacement) {
            this.setNames = setNames;
            this.setValues = setValues;
            this.setNamesAscii = setNamesAscii;
            this.setValuesCompiled = setValuesCompiled;
            this.addNames = addNames;
            this.addValues = addValues;
            this.addNamesAscii = addNamesAscii;
            this.addValuesCompiled = addValuesCompiled;
            this.removeNames = removeNames;
            this.removeNamesAscii = removeNamesAscii;
            this.uriPrefixFrom = uriPrefixFrom;
            this.uriPrefixTo = uriPrefixTo;
            this.regexPattern = regexPattern;
            this.regexReplacement = regexReplacement;
            this.uriRewriteCache = (uriPrefixFrom != null || regexPattern != null)
                    ? new UriRewriteEntry[URI_REWRITE_CACHE_SIZE]
                    : null;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context instanceof GatewayRequestContext gatewayContext && gatewayContext.getRequest() != null) {
                HttpHeaders headers = gatewayContext.getRequest().headers();
                for (int i = 0; i < setNamesAscii.length; i++) {
                    headers.set(setNamesAscii[i], setValuesCompiled[i]);
                }
                for (int i = 0; i < addNamesAscii.length; i++) {
                    headers.add(addNamesAscii[i], addValuesCompiled[i]);
                }
                for (int i = 0; i < removeNamesAscii.length; i++) {
                    headers.remove(removeNamesAscii[i]);
                }
            } else {
                for (int i = 0; i < setNames.length; i++) {
                    context.setRequestHeader(setNames[i], setValues[i]);
                }
                for (int i = 0; i < addNames.length; i++) {
                    context.addRequestHeader(addNames[i], addValues[i]);
                }
                for (int i = 0; i < removeNames.length; i++) {
                    context.removeRequestHeader(removeNames[i]);
                }
            }
            if (uriRewriteCache != null) {
                rewriteUriIfMatched(context);
            }
            return chain.doFilter(context);
        }

        private void rewriteUriIfMatched(RequestContext context) {
            String uri = context.requestUri();
            if (uri == null || uri.isEmpty()) {
                return;
            }
            int hash = uri.hashCode();
            int slot = (hash ^ (hash >>> 16)) & URI_REWRITE_CACHE_MASK;
            UriRewriteEntry cached = uriRewriteCache[slot];
            if (cached != null && (cached.source == uri || cached.source.equals(uri))) {
                if (cached.rewritten != null) {
                    context.setRequestUri(cached.rewritten);
                }
                return;
            }
            String rewritten = computeRewrittenUri(uri);
            if (uri.length() <= MAX_CACHED_REWRITE_URI_LENGTH) {
                uriRewriteCache[slot] = new UriRewriteEntry(uri, rewritten);
            }
            if (rewritten != null) {
                context.setRequestUri(rewritten);
            }
        }

        private String computeRewrittenUri(String uri) {
            int queryIdx = uri.indexOf('?');
            if (regexPattern == null) {
                return computePrefixOnly(uri, queryIdx);
            }
            String path = queryIdx >= 0 ? uri.substring(0, queryIdx) : uri;
            boolean changed = false;
            if (uriPrefixFrom != null && path.startsWith(uriPrefixFrom)) {
                path = replacePrefix(path, uriPrefixFrom.length(), uriPrefixTo);
                changed = true;
            }
            Matcher matcher = regexPattern.matcher(path);
            if (matcher.find()) {
                path = matcher.replaceFirst(regexReplacement);
                changed = true;
            }
            if (!changed) {
                return null;
            }
            if (path.isEmpty()) {
                path = "/";
            }
            String rewritten;
            if (queryIdx >= 0) {
                int queryLen = uri.length() - queryIdx;
                StringBuilder sb = new StringBuilder(path.length() + queryLen);
                sb.append(path).append(uri, queryIdx, uri.length());
                rewritten = sb.toString();
            } else {
                rewritten = path;
            }
            return BuiltinPluginSupport.containsLineBreakOrNull(rewritten) ? null : rewritten;
        }

        private String computePrefixOnly(String uri, int queryIdx) {
            int pathLen = queryIdx >= 0 ? queryIdx : uri.length();
            int fromLen = uriPrefixFrom.length();
            if (pathLen < fromLen || !uri.startsWith(uriPrefixFrom)) {
                return null;
            }
            String rewritten;
            if (uriPrefixTo.isEmpty() && pathLen == fromLen) {
                if (queryIdx < 0) {
                    rewritten = "/";
                } else {
                    StringBuilder sb = new StringBuilder(1 + uri.length() - queryIdx);
                    sb.append('/').append(uri, queryIdx, uri.length());
                    rewritten = sb.toString();
                }
            } else if (fromLen == uri.length()) {
                rewritten = uriPrefixTo;
            } else {
                StringBuilder sb = new StringBuilder(uriPrefixTo.length() + uri.length() - fromLen);
                sb.append(uriPrefixTo).append(uri, fromLen, uri.length());
                rewritten = sb.toString();
            }
            return BuiltinPluginSupport.containsLineBreakOrNull(rewritten) ? null : rewritten;
        }

        private static String replacePrefix(String path, int fromLen, String to) {
            if (fromLen == path.length()) {
                return to;
            }
            StringBuilder sb = new StringBuilder(to.length() + path.length() - fromLen);
            sb.append(to).append(path, fromLen, path.length());
            return sb.toString();
        }
    }

    private record UriRewriteEntry(String source, String rewritten) {
    }
}
