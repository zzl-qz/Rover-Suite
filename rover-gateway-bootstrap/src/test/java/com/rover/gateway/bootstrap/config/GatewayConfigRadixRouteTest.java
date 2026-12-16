package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteMatchRequest;
import com.rover.gateway.core.route.RouteMatchResult;
import com.rover.gateway.core.route.RouteMatcher;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Bootstrap YAML 多维路由字段（hosts/methods/priority/conditions 与路径模式）绑定与校验测试。
 */
class GatewayConfigRadixRouteTest {

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    @Test
    void yamlBindsValidatesMapsAndMatchesMultiDimensionalRoutes() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: health-exact
                        businessPrefix: =/api/health
                        stripPrefix: /api
                        methods:
                          - get
                        targetUrl: http://127.0.0.1:8081
                      - id: user-get
                        businessPrefix: /api/users/:id
                        hosts:
                          - API.Example.COM
                          - "*.canary.example.com"
                        methods:
                          - GET
                        priority: 20
                        conditions:
                          - source: header
                            name: X-Env
                            operator: "=="
                            value: canary
                          - source: query
                            name: region
                            operator: in
                            values:
                              - us
                              - eu
                          - source: query
                            name: ver
                            operator: "~="
                            value: "^v[1-9]$"
                          - source: header
                            name: X-Request-Id
                            operator: exists
                        targetUrl: http://127.0.0.1:8082
                      - id: user-post
                        businessPrefix: /api/users/:id
                        methods:
                          - POST
                        targetUrl: http://127.0.0.1:8083
                      - id: static-assets
                        businessPrefix: /static/*filepath
                        targetUrl: http://127.0.0.1:8084
                """;

        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        assertDoesNotThrow(config::validate);

        List<RouteConfig> routes = config.toRouteConfigs();
        assertEquals(4, routes.size());

        RouteConfig userGet = routes.get(1);
        assertEquals(List.of("api.example.com", "*.canary.example.com"), userGet.getHosts());
        assertEquals(List.of("GET"), userGet.getMethods());
        assertEquals(20, userGet.getPriority());
        assertEquals(4, userGet.getConditions().size());

        RouteMatcher matcher = new RouteMatcher(routes);
        RouteMatchResult hit = matcher.match(new RouteMatchRequest(
                "/api/users/42",
                "GET",
                "v1.canary.example.com:443",
                Map.of("X-Env", "canary", "X-Request-Id", "req-1")::get,
                Map.of("region", "eu", "ver", "v2")::get));
        assertNotNull(hit);
        assertEquals("user-get", hit.route().getId());
        assertEquals(Map.of("id", "42"), hit.pathParams());

        RouteMatchResult postHit = matcher.match(new RouteMatchRequest(
                "/api/users/42", "POST", "any.host", Map.<String, String>of()::get, Map.<String, String>of()::get));
        assertNotNull(postHit);
        assertEquals("user-post", postHit.route().getId());
        assertEquals(Map.of("id", "42"), postHit.pathParams());

        RouteMatchResult assetHit = matcher.match(RouteMatchRequest.ofPath("/static/css/site.css"));
        assertNotNull(assetHit);
        assertEquals("static-assets", assetHit.route().getId());
        assertEquals(Map.of("filepath", "css/site.css"), assetHit.pathParams());
    }

    @Test
    void validatorRejectsInvalidRegexAndDuplicateSignaturesInYaml() throws Exception {
        String badRegexYaml = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: bad-regex
                        businessPrefix: /api/demo
                        targetUrl: http://127.0.0.1:8081
                        conditions:
                          - source: header
                            name: X-Tag
                            operator: "~="
                            value: "(unclosed"
                """;
        GatewayConfig badRegex = YAML_MAPPER.readValue(badRegexYaml, GatewayConfig.class);
        IllegalArgumentException regexErr = assertThrows(IllegalArgumentException.class, badRegex::validate);
        assertTrue(regexErr.getMessage().contains("正则"));

        String dupYaml = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: r1
                        businessPrefix: /api/demo
                        methods: [GET]
                        targetUrl: http://127.0.0.1:8081
                      - id: r2
                        businessPrefix: /api/demo
                        methods: [get]
                        targetUrl: http://127.0.0.1:8082
                """;
        GatewayConfig dup = YAML_MAPPER.readValue(dupYaml, GatewayConfig.class);
        IllegalStateException dupErr = assertThrows(IllegalStateException.class, dup::validate);
        assertTrue(dupErr.getMessage().contains("businessPrefix 重复"));
    }

    @Test
    void validatorRejectsInvalidHostMethodAndWildcardPositionInYaml() throws Exception {
        String badWildcard = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: bad-wild
                        businessPrefix: /static/*filepath/more
                        targetUrl: http://127.0.0.1:8081
                """;
        GatewayConfig badWildConfig = YAML_MAPPER.readValue(badWildcard, GatewayConfig.class);
        assertThrows(IllegalArgumentException.class, badWildConfig::validate);

        String badMethod = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: bad-method
                        businessPrefix: /api/demo
                        methods: [INVALID]
                        targetUrl: http://127.0.0.1:8081
                """;
        GatewayConfig badMethodConfig = YAML_MAPPER.readValue(badMethod, GatewayConfig.class);
        assertThrows(IllegalArgumentException.class, badMethodConfig::validate);

        String badHost = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: bad-host
                        businessPrefix: /api/demo
                        hosts: ["api.example.com:8080"]
                        targetUrl: http://127.0.0.1:8081
                """;
        GatewayConfig badHostConfig = YAML_MAPPER.readValue(badHost, GatewayConfig.class);
        assertThrows(IllegalArgumentException.class, badHostConfig::validate);
    }
}
