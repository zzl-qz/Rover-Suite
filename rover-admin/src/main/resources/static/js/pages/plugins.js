/** 插件中心页（已注册插件目录 + 可复用插件组合模板）与插件预设公共工具。 */
window.RoverAdminPages = window.RoverAdminPages || {};

(function () {
    'use strict';

    const PLUGIN_CATEGORIES = {
        observability: { id: 'observability', label: '可观测性', labelEn: 'Observability' },
        security: { id: 'security', label: '安全与鉴权', labelEn: 'Security & Auth' },
        traffic: { id: 'traffic', label: '流量治理与容错', labelEn: 'Traffic & Resilience' },
        transform: { id: 'transform', label: '协议与报文改写', labelEn: 'Protocol & Transform' },
        extensibility: { id: 'extensibility', label: '扩展生态', labelEn: 'Extensibility' },
    };

    const PLUGIN_CATEGORY_ORDER = [
        'observability',
        'security',
        'traffic',
        'transform',
        'extensibility',
    ];

    const PLUGIN_PRESETS = {
        'access-log': {
            defaultPriority: 10,
            category: 'observability',
            label: '访问日志',
            description: '异步无锁结构化 JSON 访问日志，支持采样策略、敏感头脱敏与 stdout / file / http 批量刷盘',
            descriptionEn: 'Lock-free async structured JSON access log supporting sampling, header redaction, and stdout/file/http batch sinks.',
            hint: '热路径无锁 MPSC 入队，支持 sink: stdout / file / http（可选 format: jsonl / otlp）；错误与慢请求可通过 alwaysLogErrors / slowThresholdMs 强制记录。',
            config: {
                sink: 'stdout',
                sampleRate: 1.0,
                alwaysLogErrors: true,
                slowThresholdMs: 1000,
                includeHeaders: ['User-Agent', 'X-Request-Id'],
                redactHeaders: ['Authorization', 'Cookie'],
            },
            examples: [
                {
                    id: 'stdout',
                    label: '标准输出 (stdout)',
                    description: '默认输出到标准输出，适合容器采集',
                    config: {
                        sink: 'stdout',
                        sampleRate: 1.0,
                        alwaysLogErrors: true,
                        slowThresholdMs: 1000,
                        includeHeaders: ['User-Agent', 'X-Request-Id'],
                        redactHeaders: ['Authorization', 'Cookie'],
                    },
                },
                {
                    id: 'file',
                    label: '滚动文件 (file)',
                    description: '按文件体积滚动落盘并保留历史备份',
                    config: {
                        sink: 'file',
                        filePath: 'logs/rover-access.log',
                        maxFileSizeMb: 100,
                        maxBackups: 5,
                        sampleRate: 1.0,
                        alwaysLogErrors: true,
                        slowThresholdMs: 1000,
                        includeHeaders: ['User-Agent', 'X-Request-Id'],
                        redactHeaders: ['Authorization', 'Cookie'],
                    },
                },
                {
                    id: 'http-otlp',
                    label: 'HTTP / OTLP 批量推送',
                    description: '异步批量推送至 OTLP Logs 或 JSONL HTTP 接收端',
                    config: {
                        sink: 'http',
                        httpEndpoint: 'http://127.0.0.1:4318/v1/logs',
                        format: 'otlp',
                        batchSize: 64,
                        flushIntervalMs: 1000,
                        httpTimeoutMs: 3000,
                        sampleRate: 0.2,
                        alwaysLogErrors: true,
                        slowThresholdMs: 1000,
                        redactHeaders: ['Authorization', 'Cookie'],
                    },
                },
            ],
        },
        'mock-response': {
            defaultPriority: 50,
            category: 'transform',
            label: 'Mock 响应',
            description: '直接短路返回自定义状态码、响应头与响应体，便于接口联调、静态响应与紧急降级',
            descriptionEn: 'Short-circuits requests with custom status code, headers, and body for mocking or emergency fallback.',
            hint: '命中路由后直接返回设定响应，不再转发至上游；支持 status、contentType、headers 与 body。',
            config: {
                status: 200,
                contentType: 'application/json; charset=UTF-8',
                headers: { 'X-Mock': 'true' },
                body: '{"ok":true}',
            },
        },
        'proxy-cache': {
            defaultPriority: 80,
            category: 'traffic',
            label: '代理响应缓存',
            description: 'GET/HEAD 热点响应代理缓存，支持内存有界 LRU+TTL 与 Redis 分布式存储及 HTTP Cache-Control 语义',
            descriptionEn: 'GET/HEAD response proxy cache supporting bounded memory LRU+TTL or Redis store with HTTP Cache-Control semantics.',
            hint: '仅缓存 GET/HEAD 且严格遵守 Cache-Control（no-cache/no-store/private 自动 BYPASS）；store: "redis" 底层基于共享 Lettuce 连接池，支持单机、TLS（rediss:// 或 redisTls）、Sentinel 与 Cluster，Redis 异常时优雅旁路。',
            config: {
                store: 'memory',
                maxEntries: 1024,
                maxBodyBytes: 262144,
                ttlSeconds: 30,
                cacheStatuses: [200, 301, 302, 404],
                varyHeaders: ['Accept-Language'],
            },
            examples: [
                {
                    id: 'memory',
                    label: '内存 LRU+TTL (memory)',
                    description: '单节点有界内存 LRU 缓存，亚毫秒短路命中',
                    config: {
                        store: 'memory',
                        maxEntries: 1024,
                        maxBodyBytes: 262144,
                        ttlSeconds: 30,
                        cacheStatuses: [200, 301, 302, 404],
                        varyHeaders: ['Accept-Language'],
                    },
                },
                {
                    id: 'redis',
                    label: 'Redis 分布式缓存 (store: redis)',
                    description: '多节点共享 Redis 缓存（基于共享 Lettuce 连接池，支持单机、TLS rediss://、Sentinel 与 Cluster，异常自动 BYPASS）',
                    config: {
                        store: 'redis',
                        redisHost: '127.0.0.1',
                        redisPort: 6379,
                        redisDatabase: 0,
                        redisTimeoutMs: 50,
                        redisPoolSize: 8,
                        redisKeyPrefix: 'rover:cache:',
                        maxBodyBytes: 262144,
                        ttlSeconds: 30,
                        cacheStatuses: [200, 301, 302, 404],
                        varyHeaders: ['Accept-Language'],
                    },
                },
            ],
        },
        'ip-restriction': {
            defaultPriority: 100,
            category: 'security',
            label: 'IP 黑白名单',
            description: '基于 IPv4/IPv6 与 CIDR 网段的来源 IP 黑白名单访问控制',
            descriptionEn: 'Client IP access control supporting IPv4/IPv6 addresses and CIDR allowlists or denylists.',
            hint: '配置 whitelist 时仅放行匹配网段，配置 blacklist 时拒绝匹配网段；支持单 IP 与 CIDR（如 10.0.0.0/8）。',
            config: {
                whitelist: ['127.0.0.1', '10.0.0.0/8'],
                blacklist: [],
                status: 403,
                message: 'Forbidden',
            },
        },
        'request-validation': {
            defaultPriority: 115,
            category: 'security',
            label: '请求参数校验',
            description: '零依赖前置校验必填 Header / Query、Query 正则与递归 JSON Schema 请求体',
            descriptionEn: 'Zero-dependency request validation for required headers, query params/regexes, and recursive JSON Schema bodies.',
            hint: '支持 requiredHeaders、requiredQueryParams、queryPatterns 正则与递归 bodySchema（object/array/string/integer/number/boolean），违例立即短路返回结构化 400。',
            config: {
                requiredHeaders: ['X-Tenant-Id'],
                requiredQueryParams: [],
                queryPatterns: {},
                maxBodyBytes: 65536,
                status: 400,
                bodySchema: {
                    type: 'object',
                    required: ['name'],
                    properties: {
                        name: { type: 'string', minLength: 1, maxLength: 64 },
                    },
                },
            },
        },
        waf: {
            defaultPriority: 120,
            category: 'security',
            label: 'WAF 安全防护',
            description: '线性时间 O(n) Aho-Corasick 自动机抗 ReDoS WAF，支持 6 类规则集、有界正文扫描与自定义热规则',
            descriptionEn: 'Linear-time O(n) Aho-Corasick ReDoS-safe WAF with 6 built-in rulesets, bounded body inspection, and custom hot rules.',
            hint: '支持 block / log 双模式；开启 inspectBody 时受 maxBodyInspectBytes（64..1048576）有界保护，customRules 支持热加载 { id, category, pattern } 规则条目。',
            config: {
                mode: 'block',
                rulesets: ['sqli', 'xss', 'path-traversal', 'cmd-injection', 'ssrf', 'scanner'],
                inspectPath: true,
                inspectQuery: true,
                inspectBody: false,
                maxBodyInspectBytes: 65536,
                customRules: [],
                status: 403,
                message: 'Blocked by WAF',
            },
            examples: [
                {
                    id: 'block-default',
                    label: '默认拦截 (Path/Query/Header)',
                    description: '启用全部 6 类内置规则集，仅扫描路径、Query 与默认请求头',
                    config: {
                        mode: 'block',
                        rulesets: ['sqli', 'xss', 'path-traversal', 'cmd-injection', 'ssrf', 'scanner'],
                        inspectPath: true,
                        inspectQuery: true,
                        inspectBody: false,
                        maxBodyInspectBytes: 65536,
                        customRules: [],
                        status: 403,
                        message: 'Blocked by WAF',
                    },
                },
                {
                    id: 'body-and-custom-rules',
                    label: '正文扫描 + 自定义规则',
                    description: '开启 inspectBody、设置 maxBodyInspectBytes 并热加载 customRules',
                    config: {
                        mode: 'block',
                        rulesets: ['sqli', 'xss', 'path-traversal', 'cmd-injection', 'ssrf', 'scanner'],
                        inspectPath: true,
                        inspectQuery: true,
                        inspectBody: true,
                        maxBodyInspectBytes: 65536,
                        customRules: [
                            { id: 'custom-env-probe', category: 'custom', pattern: '/.env' },
                        ],
                        status: 403,
                        message: 'Blocked by WAF',
                    },
                },
                {
                    id: 'log-observe',
                    label: '灰度观测模式 (mode: log)',
                    description: '仅记录命中审计日志不拦截流量，便于规则灰度验证',
                    config: {
                        mode: 'log',
                        rulesets: ['sqli', 'xss', 'path-traversal', 'cmd-injection', 'ssrf', 'scanner'],
                        inspectPath: true,
                        inspectQuery: true,
                        inspectBody: true,
                        maxBodyInspectBytes: 65536,
                        customRules: [],
                        status: 403,
                        message: 'Blocked by WAF',
                    },
                },
            ],
        },
        cors: {
            defaultPriority: 150,
            category: 'security',
            label: 'CORS 跨域',
            description: '标准跨源资源共享（CORS）响应头注入与 OPTIONS 预检请求处理',
            descriptionEn: 'Standard Cross-Origin Resource Sharing (CORS) header injection and OPTIONS preflight handling.',
            hint: '开启 allowCredentials: true 时请指定明确域名列表而非通配符 *；支持 allowOrigins、allowMethods、allowHeaders、exposeHeaders 与 maxAgeSeconds。',
            config: {
                allowOrigins: ['*'],
                allowMethods: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'],
                allowHeaders: ['*'],
                allowCredentials: false,
                maxAgeSeconds: 3600,
            },
        },
        'circuit-breaker': {
            defaultPriority: 170,
            category: 'traffic',
            label: '路由熔断器',
            description: '路由级无锁原子熔断器（CLOSED / OPEN / HALF_OPEN），支持 5xx 错误率与慢调用率双阈值降级',
            descriptionEn: 'Lock-free route circuit breaker (CLOSED/OPEN/HALF_OPEN) with 5xx error-rate and slow-call-rate thresholds.',
            hint: '秒级滑动窗达到 minRequests 后评估 errorRateThreshold 与 slowCallRateThreshold；熔断开启时返回降级响应并注入 X-Circuit-Breaker: OPEN。',
            config: {
                windowSeconds: 10,
                minRequests: 20,
                errorRateThreshold: 0.5,
                slowCallMs: 2000,
                slowCallRateThreshold: 0.8,
                openDurationSeconds: 15,
                halfOpenMaxCalls: 3,
                fallbackStatus: 503,
                fallbackBody: '{"error":"circuit_open"}',
            },
        },
        'fault-injection': {
            defaultPriority: 180,
            category: 'traffic',
            label: '故障注入',
            description: '按百分比注入非阻塞延迟（delay）或中止响应（abort），用于混沌演练与容错验证',
            descriptionEn: 'Percentage-based non-blocking delay and abort fault injection for chaos testing and resilience verification.',
            hint: 'delay.percentage 与 abort.percentage 取值范围 0..100；延迟基于 Netty EventLoop 定时调度，不阻塞 I/O 线程。',
            config: {
                delay: {
                    durationMillis: 200,
                    percentage: 10.0,
                },
                abort: {
                    status: 503,
                    body: 'Injected Fault',
                    percentage: 0.0,
                },
            },
        },
        'key-auth': {
            defaultPriority: 200,
            category: 'security',
            label: 'API Key 鉴权',
            description: '基于请求头或查询参数的 API Key 静态凭证校验，支持消费者身份透传与凭证隐藏',
            descriptionEn: 'API Key authentication via request header or query parameter with consumer header injection and credential hiding.',
            hint: 'keys 映射格式为 { "<apiKey>": "<consumerId>" }；hideCredentials: true 可在转发上游前剔除原始凭证头。',
            config: {
                header: 'X-API-Key',
                keys: { 'demo-secret-key': 'demo-consumer' },
                consumerHeader: 'X-Consumer-Id',
                hideCredentials: true,
                status: 401,
                message: 'Unauthorized',
            },
        },
        'jwt-auth': {
            defaultPriority: 210,
            category: 'security',
            label: 'JWT 鉴权',
            description: '零依赖校验 HS/RS/ES 系列 JWT 签名与标准声明，支持静态密钥、PEM 公钥、远程 JWKS 与 OIDC 自动发现',
            descriptionEn: 'Zero-dependency JWT verification for HS/RS/ES algorithms with static secret, PEM publicKey, remote jwksUri, and OIDC discovery.',
            hint: '支持 HS256/384/512、RS256/384/512、ES256/384/512；密钥来源 secret / publicKey / jwks / jwksUri / oidcIssuer 五选一且互斥，非对称源禁止启用对称 HS* 算法。',
            config: {
                algorithm: 'HS256',
                secret: 'change-me-in-production',
                header: 'Authorization',
                prefix: 'Bearer ',
                requireExp: true,
                clockSkewSeconds: 30,
                subjectHeader: 'X-User-Id',
                hideCredentials: false,
            },
            examples: [
                {
                    id: 'hs256-secret',
                    label: 'HS256 对称密钥 (secret)',
                    description: '基于静态 HMAC 共享密钥校验 HS256 签名',
                    config: {
                        algorithm: 'HS256',
                        secret: 'change-me-in-production',
                        header: 'Authorization',
                        prefix: 'Bearer ',
                        requireExp: true,
                        clockSkewSeconds: 30,
                        subjectHeader: 'X-User-Id',
                        hideCredentials: false,
                    },
                },
                {
                    id: 'rs256-public-key',
                    label: 'RS256 静态公钥 (publicKey)',
                    description: '使用 PEM 格式 RSA 公钥校验 RS256 签名',
                    config: {
                        algorithm: 'RS256',
                        publicKey: '-----BEGIN PUBLIC KEY-----\nREPLACE_WITH_RSA_PUBLIC_KEY\n-----END PUBLIC KEY-----',
                        header: 'Authorization',
                        prefix: 'Bearer ',
                        requireExp: true,
                        clockSkewSeconds: 30,
                        subjectHeader: 'X-User-Id',
                        hideCredentials: false,
                    },
                },
                {
                    id: 'es256-jwks-uri',
                    label: 'RS256/ES256 远程 JWKS (jwksUri)',
                    description: '从远程 JWKS 端点拉取公钥并支持 kid 密钥平滑轮转',
                    config: {
                        algorithms: ['RS256', 'ES256'],
                        jwksUri: 'https://idp.example.com/.well-known/jwks.json',
                        jwksRefreshSeconds: 300,
                        jwksTimeoutMs: 3000,
                        issuer: 'https://idp.example.com',
                        audience: 'rover-api',
                        header: 'Authorization',
                        prefix: 'Bearer ',
                        requireExp: true,
                        clockSkewSeconds: 30,
                        subjectHeader: 'X-User-Id',
                        hideCredentials: false,
                    },
                },
                {
                    id: 'oidc-discovery',
                    label: 'OIDC 自动发现 (oidcIssuer)',
                    description: '通过 /.well-known/openid-configuration 自动发现 JWKS 验签公钥',
                    config: {
                        algorithms: ['RS256', 'ES256'],
                        oidcIssuer: 'https://accounts.example.com',
                        jwksRefreshSeconds: 300,
                        jwksTimeoutMs: 3000,
                        audience: 'rover-api',
                        header: 'Authorization',
                        prefix: 'Bearer ',
                        requireExp: true,
                        clockSkewSeconds: 30,
                        subjectHeader: 'X-User-Id',
                        hideCredentials: false,
                    },
                },
            ],
        },
        'ext-plugin-pre-req': {
            defaultPriority: 250,
            category: 'extensibility',
            label: '外部多语言插件',
            description: '通过高性能二进制帧协议（TCP / UDS）调用 Go / Rust / Python / Node.js 等外部插件 Runner',
            descriptionEn: 'Invokes external polyglot plugin runners (Go/Rust/Python/Node.js) over binary TCP or Unix Domain Socket protocol.',
            hint: 'socket 支持 tcp://host:port 或 unix:///path.sock；allowDegradation: true 可在外部 Runner 超时或不可达时放行降级。',
            config: {
                socket: 'tcp://127.0.0.1:19900',
                conf: [{ name: 'rust-tag', value: { setHeaders: { 'X-Ext-Tag': 'rust' } } }],
                timeoutMillis: 500,
                poolSize: 8,
                allowDegradation: false,
            },
        },
        'rate-limit': {
            defaultPriority: 300,
            category: 'traffic',
            label: '路由限流',
            description: '支持令牌桶与滑动窗口的路由级限流（本地无锁 GCRA + Redis 分布式原子 Lua 限流与本地降级）',
            descriptionEn: 'Route-level token bucket and sliding window rate limiting with local lock-free GCRA and distributed Redis Lua mode.',
            hint: '支持 policy: "local" 与 policy: "redis"；底层基于共享 Lettuce 连接池，支持单机、TLS（rediss:// 或 redisTls）、Sentinel 与 Cluster，生产建议开启 fallbackToLocal: true 在 Redis 异常时自动降级本地限流。',
            config: {
                policy: 'local',
                algorithm: 'token_bucket',
                permitsPerSecond: 100,
                burst: 200,
                key: 'route',
                status: 429,
                message: 'Too Many Requests',
            },
            examples: [
                {
                    id: 'local-token-bucket',
                    label: '本地无锁令牌桶 (local)',
                    description: '单节点无锁 GCRA 令牌桶，零外部依赖与超低延迟',
                    config: {
                        policy: 'local',
                        algorithm: 'token_bucket',
                        permitsPerSecond: 100,
                        burst: 200,
                        key: 'route',
                        status: 429,
                        message: 'Too Many Requests',
                    },
                },
                {
                    id: 'redis-distributed',
                    label: 'Redis 分布式限流 (policy: redis)',
                    description: '多节点共享 Redis 原子 Lua 限流（基于共享 Lettuce 连接池，支持单机、TLS rediss://、Sentinel 与 Cluster；建议保持 fallbackToLocal: true）',
                    config: {
                        policy: 'redis',
                        algorithm: 'token_bucket',
                        permitsPerSecond: 100,
                        burst: 200,
                        key: 'ip',
                        redisHost: '127.0.0.1',
                        redisPort: 6379,
                        redisDatabase: 0,
                        redisTimeoutMs: 50,
                        redisPoolSize: 8,
                        redisKeyPrefix: 'rover:rl:',
                        fallbackToLocal: true,
                        failOpen: false,
                        status: 429,
                        message: 'Too Many Requests',
                    },
                },
                {
                    id: 'local-sliding-window',
                    label: '滑动窗口按 Header 限流',
                    description: '按指定请求头（如租户 ID）执行固定时间窗计数限流',
                    config: {
                        policy: 'local',
                        algorithm: 'sliding_window',
                        limit: 60,
                        windowSeconds: 60,
                        key: 'header:X-Tenant-Id',
                        status: 429,
                        message: 'Too Many Requests',
                    },
                },
            ],
        },
        'grpc-transcode': {
            defaultPriority: 390,
            category: 'transform',
            label: 'gRPC 透明转码',
            description: 'HTTP/JSON ↔ gRPC 透明转码，自动封装/剥离 5 字节 gRPC 帧头并映射 grpc-status 到 HTTP 状态码',
            descriptionEn: 'Transparent HTTP/JSON to gRPC transcoding with 5-byte gRPC frame framing/decoding and grpc-status to HTTP mapping.',
            hint: '请求路径重写为 /{service}/{method} 并封装 5 字节 gRPC 长度前缀帧；contentType 必须以 application/grpc 开头，timeoutMs 转为 grpc-timeout 头。',
            config: {
                service: 'demo.Greeter',
                method: 'SayHello',
                timeoutMs: 3000,
                contentType: 'application/grpc+json',
                maxBodyBytes: 1048576,
            },
        },
        'header-rewrite': {
            defaultPriority: 400,
            category: 'transform',
            label: '请求头/路径改写',
            description: '转发上游前对请求头执行覆盖（set）、追加（add）、删除（remove）及可选路径改写',
            descriptionEn: 'Rewrites upstream request headers (set/add/remove) and optional request URI path before proxying.',
            hint: 'set 覆盖已有头，add 追加多值头，remove 按名称删除；改写发生在转发至上游前。',
            config: {
                set: { 'X-Gateway': 'rover' },
                add: {},
                remove: [],
            },
        },
        'response-rewrite': {
            defaultPriority: 450,
            category: 'transform',
            label: '响应头改写',
            description: '返回客户端前对响应头执行覆盖（set）、追加（add）与删除（remove）',
            descriptionEn: 'Modifies downstream HTTP response headers via set, add, and remove operations.',
            hint: '常用于注入安全响应头（如 Strict-Transport-Security、X-Content-Type-Options）或隐藏上游内部标识头。',
            config: {
                set: { 'X-Powered-By': 'Rover' },
                add: {},
                remove: [],
            },
        },
        'response-compress': {
            defaultPriority: 460,
            category: 'transform',
            label: '响应流式压缩',
            description: '流式透明响应压缩，按 Accept-Encoding 权重协商（仅支持 gzip / deflate），零全量缓冲',
            descriptionEn: 'Streaming transparent response compression with Accept-Encoding negotiation (supports gzip and deflate only; zero full buffering).',
            hint: '当前仅支持 gzip 与 deflate 两种编码；level 范围 1..9，响应体小于 minLength、已压缩或不在 contentTypes 白名单内时自动跳过。',
            config: {
                level: 6,
                minLength: 1024,
                encodings: ['gzip', 'deflate'],
                contentTypes: ['application/json', 'text/*', 'application/javascript', 'application/xml', 'image/svg+xml'],
            },
        },
        'traffic-mirror': {
            defaultPriority: 480,
            category: 'traffic',
            label: '影子流量镜像',
            description: '按采样比例异步复制请求至影子目标环境，支持并发上限与超时隔离，绝不影响主链路响应',
            descriptionEn: 'Asynchronously mirrors sampled traffic to a shadow upstream with inflight concurrency and timeout isolation.',
            hint: 'sampleRatio 范围 0..1；镜像请求完全异步发后即忘，受 maxInflight 与 timeoutMillis 有界保护，不影响主请求延迟。',
            config: {
                host: 'http://127.0.0.1:9090',
                sampleRatio: 0.1,
                timeoutMillis: 1000,
                maxInflight: 64,
            },
        },
    };

    const BUILTIN_PLUGIN_ORDER = [
        'access-log',
        'mock-response',
        'proxy-cache',
        'ip-restriction',
        'request-validation',
        'waf',
        'cors',
        'circuit-breaker',
        'fault-injection',
        'key-auth',
        'jwt-auth',
        'ext-plugin-pre-req',
        'rate-limit',
        'grpc-transcode',
        'header-rewrite',
        'response-rewrite',
        'response-compress',
        'traffic-mirror',
    ];

    let entrySeq = 0;

    function nextEntryKey() {
        entrySeq += 1;
        return 'plg-' + entrySeq;
    }

    function deepClone(value) {
        return JSON.parse(JSON.stringify(value));
    }

    function presetMetaFor(name) {
        const key = String(name || '').trim();
        return PLUGIN_PRESETS[key] || null;
    }

    function presetCategoryOf(name) {
        const preset = presetMetaFor(name);
        if (!preset || !preset.category) {
            return { id: 'custom', label: '自定义 / SPI', labelEn: 'Custom / SPI' };
        }
        return PLUGIN_CATEGORIES[preset.category] || { id: preset.category, label: preset.category, labelEn: preset.category };
    }

    function presetExamplesFor(name) {
        const preset = presetMetaFor(name);
        if (!preset || !Array.isArray(preset.examples)) {
            return [];
        }
        return preset.examples.map(ex => ({
            id: ex.id,
            label: ex.label,
            description: ex.description || '',
            config: deepClone(ex.config),
        }));
    }

    function presetConfigFor(name, exampleId) {
        const key = String(name || '').trim();
        const preset = PLUGIN_PRESETS[key];
        if (!preset) return {};
        if (exampleId && Array.isArray(preset.examples)) {
            const matched = preset.examples.find(ex => ex && ex.id === exampleId);
            if (matched && matched.config) {
                return deepClone(matched.config);
            }
        }
        return deepClone(preset.config);
    }

    function formatConfigJson(configObj) {
        return JSON.stringify(configObj && typeof configObj === 'object' ? configObj : {}, null, 2);
    }

    function catalogPriorityOf(name, catalogList) {
        if (Array.isArray(catalogList)) {
            const found = catalogList.find(item => item && item.name === name);
            if (found && Number.isFinite(Number(found.defaultPriority))) {
                return Number(found.defaultPriority);
            }
        }
        const preset = PLUGIN_PRESETS[name];
        return preset ? preset.defaultPriority : null;
    }

    function createPluginEntry(name, rawConfig, catalogList) {
        const cleanName = String(name || '').trim();
        const source = rawConfig && typeof rawConfig === 'object' && !Array.isArray(rawConfig)
            ? rawConfig
            : {};
        const disabled = Boolean(source._disabled);
        const hasPriority = source._priority !== undefined && source._priority !== null && source._priority !== '';
        const priority = hasPriority ? String(source._priority) : '';
        const body = {};
        Object.keys(source).forEach(k => {
            if (k !== '_disabled' && k !== '_priority') {
                body[k] = source[k];
            }
        });
        return {
            key: nextEntryKey(),
            name: cleanName,
            disabled,
            priority,
            defaultPriority: catalogPriorityOf(cleanName, catalogList),
            configText: formatConfigJson(body),
            jsonError: '',
        };
    }

    function entriesFromPluginsMap(pluginsMap, catalogList) {
        if (!pluginsMap || typeof pluginsMap !== 'object' || Array.isArray(pluginsMap)) {
            return [];
        }
        const rows = Object.keys(pluginsMap).map(name =>
            createPluginEntry(name, pluginsMap[name], catalogList));
        rows.sort((a, b) => {
            const pa = effectivePriority(a);
            const pb = effectivePriority(b);
            if (pa !== pb) return pa - pb;
            return a.name.localeCompare(b.name);
        });
        return rows;
    }

    function effectivePriority(entry) {
        const custom = String(entry.priority ?? '').trim();
        if (custom !== '' && /^-?\d+$/.test(custom)) {
            return Number(custom);
        }
        return entry.defaultPriority !== null && entry.defaultPriority !== undefined
            ? Number(entry.defaultPriority)
            : 1000;
    }

    function parseEntryJson(entry) {
        const text = String((entry && entry.configText) ?? '').trim();
        if (!text) {
            if (entry) entry.jsonError = '';
            return {};
        }
        try {
            const parsed = JSON.parse(text);
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
                if (entry) entry.jsonError = '插件配置必须是 JSON 对象（{ ... }）';
                return null;
            }
            if (entry) entry.jsonError = '';
            return parsed;
        } catch (err) {
            if (entry) entry.jsonError = 'JSON 语法错误：' + err.message;
            return null;
        }
    }

    function buildPluginsMapFromEntries(entries) {
        const list = Array.isArray(entries) ? entries : [];
        const plugins = {};
        const seen = new Set();
        for (let i = 0; i < list.length; i += 1) {
            const entry = list[i];
            const name = String((entry && entry.name) || '').trim();
            if (!name) {
                return { ok: false, error: '插件名称不能为空' };
            }
            if (seen.has(name)) {
                return { ok: false, error: `插件 "${name}" 重复配置，请保留一条` };
            }
            seen.add(name);
            const parsed = parseEntryJson(entry);
            if (!parsed) {
                return { ok: false, error: `插件 "${name}" 配置非法：${entry.jsonError}` };
            }
            const merged = Object.assign({}, parsed);
            delete merged._disabled;
            delete merged._priority;
            const priorityText = String(entry.priority ?? '').trim();
            if (priorityText !== '') {
                if (!/^-?\d+$/.test(priorityText)) {
                    return { ok: false, error: `插件 "${name}" 的优先级必须为整数` };
                }
                merged._priority = Number(priorityText);
            }
            if (entry.disabled) {
                merged._disabled = true;
            }
            plugins[name] = merged;
        }
        return { ok: true, plugins };
    }

    function apiGetPlugins() {
        if (typeof RoverAdminApi.getPlugins === 'function') {
            return RoverAdminApi.getPlugins();
        }
        return RoverAdminApi.api('/api/plugins');
    }

    function apiGetPluginConfigs() {
        if (typeof RoverAdminApi.getPluginConfigs === 'function') {
            return RoverAdminApi.getPluginConfigs();
        }
        return RoverAdminApi.api('/api/plugin-configs');
    }

    function apiUpdatePluginConfigs(payload) {
        if (typeof RoverAdminApi.updatePluginConfigs === 'function') {
            return RoverAdminApi.updatePluginConfigs(payload);
        }
        return RoverAdminApi.api('/api/plugin-configs', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload),
        });
    }

    window.RoverAdminPluginHelpers = {
        PLUGIN_CATEGORIES,
        PLUGIN_CATEGORY_ORDER,
        PLUGIN_PRESETS,
        BUILTIN_PLUGIN_ORDER,
        presetMetaFor,
        presetCategoryOf,
        presetExamplesFor,
        presetConfigFor,
        formatConfigJson,
        createPluginEntry,
        entriesFromPluginsMap,
        effectivePriority,
        parseEntryJson,
        buildPluginsMapFromEntries,
    };

    window.RoverAdminPages.plugins = {
        data() {
            return {
                pluginCatalog: [],
                pluginConfigs: {},
                pluginRouteSummaries: [],
                pluginsLoading: false,
                pluginsRequest: 0,
                pluginsError: null,
                pluginConfigsLoading: false,
                pluginConfigsRequest: 0,
                pluginConfigsError: null,
                pluginSearch: '',
                pluginSourceFilter: 'ALL',
                pluginCategoryFilter: 'ALL',
                pluginTemplateDrawerOpen: false,
                pluginTemplateIsNew: false,
                pluginTemplateId: '',
                pluginTemplateEntries: [],
                pluginTemplateAddSelect: '',
                pluginTemplateCustomName: '',
                pluginTemplateSaving: false,
                pluginTemplateError: null,
            };
        },

        computed: {
            pluginPresetNames() {
                return BUILTIN_PLUGIN_ORDER;
            },
            pluginCategoryOptions() {
                return [
                    { id: 'ALL', label: '全部分类', labelEn: 'All' },
                    ...PLUGIN_CATEGORY_ORDER.map(id => PLUGIN_CATEGORIES[id]),
                ];
            },
            pluginCatalogOptions() {
                const map = new Map();
                (this.pluginCatalog || []).forEach(item => {
                    if (item && item.name) {
                        const preset = presetMetaFor(item.name);
                        const cat = presetCategoryOf(item.name);
                        map.set(item.name, Object.assign({}, item, {
                            description: item.description || (preset ? preset.description : ''),
                            descriptionEn: preset ? preset.descriptionEn : '',
                            category: cat.id,
                            categoryLabel: cat.label,
                        }));
                    }
                });
                BUILTIN_PLUGIN_ORDER.forEach(name => {
                    if (!map.has(name)) {
                        const preset = PLUGIN_PRESETS[name];
                        const cat = presetCategoryOf(name);
                        map.set(name, {
                            name,
                            defaultPriority: preset.defaultPriority,
                            description: preset.description || preset.label,
                            descriptionEn: preset.descriptionEn || '',
                            category: cat.id,
                            categoryLabel: cat.label,
                            source: 'BUILTIN',
                        });
                    }
                });
                return Array.from(map.values()).sort((a, b) => {
                    const pa = Number(a.defaultPriority ?? 1000);
                    const pb = Number(b.defaultPriority ?? 1000);
                    if (pa !== pb) return pa - pb;
                    return String(a.name).localeCompare(String(b.name));
                });
            },
            filteredPluginCatalog() {
                const keyword = String(this.pluginSearch || '').trim().toLowerCase();
                const sourceFilter = this.pluginSourceFilter || 'ALL';
                const categoryFilter = this.pluginCategoryFilter || 'ALL';
                const mountedByName = new Map();
                (this.pluginRouteSummaries || []).forEach(route => {
                    const label = route.routeId || route.businessPrefix || '-';
                    (route.plugins || []).forEach(plg => {
                        if (!plg || !plg.name) return;
                        if (!mountedByName.has(plg.name)) mountedByName.set(plg.name, []);
                        mountedByName.get(plg.name).push({
                            routeId: route.routeId || '',
                            businessPrefix: route.businessPrefix || '',
                            label,
                            priority: plg.priority,
                        });
                    });
                });
                return (this.pluginCatalog || [])
                    .filter(item => Boolean(item))
                    .map(item => {
                        const preset = presetMetaFor(item.name);
                        const cat = presetCategoryOf(item.name);
                        const mountedRoutes = mountedByName.get(item.name) || [];
                        return Object.assign({}, item, {
                            label: preset ? preset.label : item.name,
                            category: cat.id,
                            categoryLabel: cat.label,
                            categoryLabelEn: cat.labelEn,
                            description: item.description || (preset ? preset.description : ''),
                            descriptionEn: preset ? preset.descriptionEn : '',
                            hint: preset ? preset.hint : '',
                            mountedRoutes,
                            mountedCount: mountedRoutes.length,
                        });
                    })
                    .filter(item => {
                        if (sourceFilter !== 'ALL' && String(item.source || '').toUpperCase() !== sourceFilter) {
                            return false;
                        }
                        if (categoryFilter !== 'ALL' && item.category !== categoryFilter) {
                            return false;
                        }
                        if (!keyword) return true;
                        const text = [
                            item.name,
                            item.label,
                            item.categoryLabel,
                            item.categoryLabelEn,
                            item.description,
                            item.descriptionEn,
                        ].filter(Boolean).join(' ').toLowerCase();
                        return text.includes(keyword);
                    });
            },
            pluginConfigIds() {
                return Object.keys(this.pluginConfigs || {}).sort();
            },
            pluginConfigRows() {
                const configs = this.pluginConfigs || {};
                const summaries = this.pluginRouteSummaries || [];
                return Object.keys(configs).sort().map(id => {
                    const bundle = configs[id] || {};
                    const pluginEntries = Object.keys(bundle).map(name => {
                        const cfg = bundle[name] || {};
                        const hasPriority = cfg._priority !== undefined && cfg._priority !== null;
                        const priority = hasPriority
                            ? Number(cfg._priority)
                            : catalogPriorityOf(name, this.pluginCatalog);
                        return {
                            name,
                            priority,
                            disabled: Boolean(cfg._disabled),
                        };
                    }).sort((a, b) => {
                        const pa = a.priority ?? 1000;
                        const pb = b.priority ?? 1000;
                        if (pa !== pb) return pa - pb;
                        return a.name.localeCompare(b.name);
                    });
                    const boundRoutes = summaries.filter(r => r && r.pluginConfigId === id);
                    return {
                        id,
                        pluginEntries,
                        boundRoutes,
                        boundCount: boundRoutes.length,
                    };
                });
            },
        },

        methods: {
            async loadPluginsPage() {
                await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
            },
            async fetchPlugins(force = false) {
                if (this.pluginsLoading && !force) return;
                const request = ++this.pluginsRequest;
                this.pluginsLoading = true;
                this.pluginsError = null;
                try {
                    const data = await apiGetPlugins();
                    if (request !== this.pluginsRequest) return;
                    this.pluginCatalog = Array.isArray(data.plugins) ? data.plugins : [];
                    if (data.pluginConfigs && typeof data.pluginConfigs === 'object') {
                        this.pluginConfigs = data.pluginConfigs;
                    }
                    this.pluginRouteSummaries = Array.isArray(data.routes) ? data.routes : [];
                } catch (e) {
                    if (request === this.pluginsRequest) this.pluginsError = e.message;
                } finally {
                    if (request === this.pluginsRequest) this.pluginsLoading = false;
                }
            },
            async fetchPluginConfigs(force = false) {
                if (this.pluginConfigsLoading && !force) return;
                const request = ++this.pluginConfigsRequest;
                this.pluginConfigsLoading = true;
                this.pluginConfigsError = null;
                try {
                    const data = await apiGetPluginConfigs();
                    if (request !== this.pluginConfigsRequest) return;
                    this.pluginConfigs = (data && data.pluginConfigs && typeof data.pluginConfigs === 'object')
                        ? data.pluginConfigs
                        : {};
                } catch (e) {
                    if (request === this.pluginConfigsRequest) this.pluginConfigsError = e.message;
                } finally {
                    if (request === this.pluginConfigsRequest) this.pluginConfigsLoading = false;
                }
            },
            pluginSourceBadgeClass(source) {
                const upper = String(source || '').toUpperCase();
                if (upper === 'BUILTIN') return 'ok';
                if (upper === 'SPI') return 'warn';
                return 'comp';
            },
            pluginPresetLabel(name) {
                const preset = PLUGIN_PRESETS[name];
                return preset ? preset.label : name;
            },
            pluginPresetCategoryLabel(name) {
                return presetCategoryOf(name).label;
            },
            pluginPresetDescription(name) {
                const preset = PLUGIN_PRESETS[name];
                if (!preset) return name;
                const cat = presetCategoryOf(name);
                return `[${cat.label}] ${preset.label}：${preset.description}\n${preset.descriptionEn}`;
            },
            pluginPresetHint(name) {
                const preset = PLUGIN_PRESETS[name];
                return preset && preset.hint ? preset.hint : '';
            },
            pluginPresetExamples(name) {
                return presetExamplesFor(name);
            },
            pluginEffectivePriority(entry) {
                return effectivePriority(entry);
            },
            openPluginTemplateDrawer(templateId = null) {
                this.pluginTemplateError = null;
                this.pluginTemplateAddSelect = '';
                this.pluginTemplateCustomName = '';
                if (templateId && this.pluginConfigs && this.pluginConfigs[templateId]) {
                    this.pluginTemplateIsNew = false;
                    this.pluginTemplateId = templateId;
                    this.pluginTemplateEntries = entriesFromPluginsMap(
                        this.pluginConfigs[templateId], this.pluginCatalog);
                } else {
                    this.pluginTemplateIsNew = true;
                    this.pluginTemplateId = '';
                    this.pluginTemplateEntries = [];
                }
                this.pluginTemplateDrawerOpen = true;
            },
            closePluginTemplateDrawer() {
                this.pluginTemplateDrawerOpen = false;
                this.pluginTemplateError = null;
            },
            addPluginToTemplate(pluginName) {
                const name = String(pluginName || '').trim();
                if (!name) {
                    this.toast('error', '请选择或输入插件名称');
                    return;
                }
                if (this.pluginTemplateEntries.some(e => e.name === name)) {
                    this.toast('error', `模板中已包含插件 "${name}"`);
                    return;
                }
                this.pluginTemplateEntries.push(
                    createPluginEntry(name, presetConfigFor(name), this.pluginCatalog));
            },
            addSelectedPluginToTemplate() {
                if (!this.pluginTemplateAddSelect) return;
                this.addPluginToTemplate(this.pluginTemplateAddSelect);
                this.pluginTemplateAddSelect = '';
            },
            addCustomPluginToTemplate() {
                const name = String(this.pluginTemplateCustomName || '').trim();
                if (!name) {
                    this.toast('error', '请输入自定义插件名');
                    return;
                }
                this.addPluginToTemplate(name);
                this.pluginTemplateCustomName = '';
            },
            removePluginFromTemplate(index) {
                this.pluginTemplateEntries.splice(index, 1);
            },
            validateTemplatePluginEntry(entry) {
                parseEntryJson(entry);
            },
            formatTemplatePluginJson(entry) {
                const parsed = parseEntryJson(entry);
                if (parsed) {
                    entry.configText = formatConfigJson(parsed);
                }
            },
            resetTemplatePluginPreset(entry) {
                entry.configText = formatConfigJson(presetConfigFor(entry.name));
                entry.jsonError = '';
            },
            applyTemplatePluginExample(entry, exampleId) {
                entry.configText = formatConfigJson(presetConfigFor(entry.name, exampleId));
                entry.jsonError = '';
            },
            async savePluginTemplate() {
                const id = String(this.pluginTemplateId || '').trim();
                if (!id) {
                    this.pluginTemplateError = '模板 ID 不能为空';
                    this.toast('error', this.pluginTemplateError);
                    return;
                }
                if (this.pluginTemplateIsNew && this.pluginConfigs && this.pluginConfigs[id]) {
                    this.pluginTemplateError = `模板 "${id}" 已存在，请更换 ID 或直接编辑已有模板`;
                    this.toast('error', this.pluginTemplateError);
                    return;
                }
                const built = buildPluginsMapFromEntries(this.pluginTemplateEntries);
                if (!built.ok) {
                    this.pluginTemplateError = built.error;
                    this.toast('error', built.error);
                    return;
                }
                const nextConfigs = deepClone(this.pluginConfigs || {});
                nextConfigs[id] = built.plugins;
                this.pluginTemplateSaving = true;
                this.pluginTemplateError = null;
                try {
                    const result = await apiUpdatePluginConfigs({ pluginConfigs: nextConfigs });
                    if (result && result.pluginConfigs) {
                        this.pluginConfigs = result.pluginConfigs;
                    }
                    this.toast('success', (result && result.message) || `模板 ${id} 已热生效`);
                    this.closePluginTemplateDrawer();
                    await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
                } catch (e) {
                    this.pluginTemplateError = e.message;
                    this.toast('error', e.message);
                } finally {
                    this.pluginTemplateSaving = false;
                }
            },
            async deletePluginTemplate(templateId) {
                const bound = (this.pluginRouteSummaries || []).filter(r => r && r.pluginConfigId === templateId);
                const warning = bound.length
                    ? `\n注意：当前有 ${bound.length} 条路由引用了该模板，直接删除可能被网关拒绝。`
                    : '';
                if (!confirm(`确定删除插件模板 "${templateId}" 吗？${warning}`)) return;
                const nextConfigs = deepClone(this.pluginConfigs || {});
                delete nextConfigs[templateId];
                try {
                    const result = await apiUpdatePluginConfigs({ pluginConfigs: nextConfigs });
                    if (result && result.pluginConfigs) {
                        this.pluginConfigs = result.pluginConfigs;
                    }
                    this.toast('success', (result && result.message) || `模板 ${templateId} 已删除并热生效`);
                    await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
                } catch (e) {
                    this.toast('error', e.message);
                }
            },
            jumpToRoutesFromPlugins(routeQuery) {
                if (routeQuery !== undefined && routeQuery !== null && typeof routeQuery !== 'object') {
                    this.routeSearch = String(routeQuery);
                }
                if (typeof this.switchPage === 'function') {
                    this.switchPage('routes');
                }
            },
        },
    };
})();
