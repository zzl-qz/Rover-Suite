package com.rover.gateway.core.k8s;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.plugin.builtin.HeaderRewritePluginFactory;
import com.rover.gateway.core.route.RouteCondition;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link K8sRouteTranslator} 单元测试：验证 Ingress 与 Gateway API HTTPRoute 的全量翻译语义。
 */
class K8sRouteTranslatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RouteValidator VALIDATOR = new RouteValidator(DiscoveryType.STATIC);

    @Test
    void translatesIngressWithPrefixExactHostAndAnnotations() throws Exception {
        String ingressJson = """
                {
                  "apiVersion": "networking.k8s.io/v1",
                  "kind": "Ingress",
                  "metadata": {
                    "name": "shop-api",
                    "namespace": "prod",
                    "annotations": {
                      "rover.gateway/priority": "120",
                      "rover.gateway/strip-prefix": "true",
                      "rover.gateway/timeout-ms": "8500",
                      "rover.gateway/plugins": "{\\"rate-limit\\":{\\"permitsPerSecond\\":200,\\"burst\\":400}}"
                    }
                  },
                  "spec": {
                    "ingressClassName": "rover",
                    "rules": [
                      {
                        "host": "API.Example.com",
                        "http": {
                          "paths": [
                            {
                              "path": "/api/orders/",
                              "pathType": "Prefix",
                              "backend": {
                                "service": {
                                  "name": "order-svc",
                                  "port": { "number": 8080 }
                                }
                              }
                            },
                            {
                              "path": "/health",
                              "pathType": "Exact",
                              "backend": {
                                "service": {
                                  "name": "health-svc",
                                  "port": { "number": 9000 }
                                }
                              }
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
                """;
        K8sSyncSettings settings = K8sSyncSettings.builder()
                .ingressClassName("rover")
                .clusterDomain("cluster.local")
                .build();
        K8sRouteTranslator translator = new K8sRouteTranslator(settings);

        List<RouteConfig> routes = translator.translateIngress(MAPPER.readTree(ingressJson));
        assertEquals(2, routes.size());

        List<RouteConfig> validated = VALIDATOR.normalizeAndValidate(routes);
        assertEquals(2, validated.size());

        RouteConfig prefixRoute = validated.get(0);
        assertEquals("k8s-ingress-prod-shop-api-r0-p0", prefixRoute.getId());
        assertEquals("/api/orders", prefixRoute.getBusinessPrefix());
        assertEquals(List.of("api.example.com"), prefixRoute.getHosts());
        assertEquals("http://order-svc.prod.svc.cluster.local:8080", prefixRoute.getTargetUrl());
        assertEquals("/api/orders", prefixRoute.getStripPrefix());
        assertEquals(120, prefixRoute.getPriority());
        assertEquals(8500, prefixRoute.getRequestTimeoutMillis());
        assertTrue(prefixRoute.getPlugins().containsKey("rate-limit"));
        assertEquals(200, prefixRoute.getPlugins().get("rate-limit").get("permitsPerSecond"));

        RouteConfig exactRoute = validated.get(1);
        assertEquals("k8s-ingress-prod-shop-api-r0-p1", exactRoute.getId());
        assertEquals("=/health", exactRoute.getBusinessPrefix());
        assertEquals("http://health-svc.prod.svc.cluster.local:9000", exactRoute.getTargetUrl());
        assertEquals("/health", exactRoute.getStripPrefix());
    }

    @Test
    void filtersIngressByClassNameAndSupportsLegacyAnnotation() throws Exception {
        String nginxIngress = """
                {
                  "metadata": { "name": "other", "namespace": "default" },
                  "spec": {
                    "ingressClassName": "nginx",
                    "defaultBackend": { "service": { "name": "web", "port": { "number": 80 } } }
                  }
                }
                """;
        String legacyRoverIngress = """
                {
                  "metadata": {
                    "name": "legacy",
                    "namespace": "team-a",
                    "annotations": {
                      "kubernetes.io/ingress.class": "rover",
                      "rover.gateway/backend-protocol": "https"
                    }
                  },
                  "spec": {
                    "defaultBackend": { "service": { "name": "secure-web", "port": { "name": "https" } } }
                  }
                }
                """;
        K8sRouteTranslator translator = new K8sRouteTranslator(
                K8sSyncSettings.builder().ingressClassName("rover").build());

        assertTrue(translator.translateIngress(MAPPER.readTree(nginxIngress)).isEmpty());

        List<RouteConfig> legacyRoutes = translator.translateIngress(MAPPER.readTree(legacyRoverIngress));
        assertEquals(1, legacyRoutes.size());
        assertEquals("k8s-ingress-team-a-legacy-default", legacyRoutes.get(0).getId());
        assertEquals("/", legacyRoutes.get(0).getBusinessPrefix());
        assertEquals("https://secure-web.team-a.svc.cluster.local:443", legacyRoutes.get(0).getTargetUrl());
    }

    @Test
    void translatesHttpRouteWithWeightedCanaryHeadersMethodAndFilters() throws Exception {
        String httpRouteJson = """
                {
                  "apiVersion": "gateway.networking.k8s.io/v1",
                  "kind": "HTTPRoute",
                  "metadata": {
                    "name": "payments-canary",
                    "namespace": "finance",
                    "annotations": {
                      "rover.gateway/priority": "200",
                      "rover.gateway/sticky-header": "X-Tenant-Id"
                    }
                  },
                  "spec": {
                    "parentRefs": [
                      { "name": "rover-public-gw" }
                    ],
                    "hostnames": [ "pay.example.com", "*.pay.example.com" ],
                    "rules": [
                      {
                        "timeouts": { "request": "4s500ms" },
                        "matches": [
                          {
                            "path": { "type": "PathPrefix", "value": "/v1/pay" },
                            "method": "POST",
                            "headers": [
                              { "type": "Exact", "name": "X-Env", "value": "canary" },
                              { "type": "RegularExpression", "name": "X-Region", "value": "^us-(east|west)$" }
                            ],
                            "queryParams": [
                              { "type": "Exact", "name": "mode", "value": "fast" }
                            ]
                          },
                          {
                            "path": { "type": "Exact", "value": "/v1/pay/ping" },
                            "method": "GET"
                          }
                        ],
                        "filters": [
                          {
                            "type": "RequestHeaderModifier",
                            "requestHeaderModifier": {
                              "set": [ { "name": "X-Gateway", "value": "rover" } ],
                              "add": [ { "name": "X-Trace-Source", "value": "k8s" } ],
                              "remove": [ "X-Debug-Secret" ]
                            }
                          },
                          {
                            "type": "URLRewrite",
                            "urlRewrite": {
                              "hostname": "internal-pay.svc",
                              "path": {
                                "type": "ReplacePrefixMatch",
                                "replacePrefixMatch": "/v2/pay"
                              }
                            }
                          }
                        ],
                        "backendRefs": [
                          { "name": "pay-v1", "port": 8080, "weight": 85 },
                          { "name": "pay-v2", "namespace": "finance-canary", "port": 8081, "weight": 15 },
                          { "name": "pay-disabled", "port": 8082, "weight": 0 }
                        ]
                      }
                    ]
                  }
                }
                """;
        K8sRouteTranslator translator = new K8sRouteTranslator(
                K8sSyncSettings.builder().gatewayName("rover-public-gw").build());

        JsonNode node = MAPPER.readTree(httpRouteJson);
        List<RouteConfig> routes = translator.translateHttpRoute(node);
        assertEquals(2, routes.size());

        List<RouteConfig> validated = VALIDATOR.normalizeAndValidate(routes);
        RouteConfig mainRoute = validated.get(0);
        assertEquals("k8s-httproute-finance-payments-canary-r0-m0", mainRoute.getId());
        assertEquals("/v1/pay", mainRoute.getBusinessPrefix());
        assertEquals(List.of("pay.example.com", "*.pay.example.com"), mainRoute.getHosts());
        assertEquals(List.of("POST"), mainRoute.getMethods());
        assertEquals(200, mainRoute.getPriority());
        assertEquals("X-Tenant-Id", mainRoute.getStickyHeader());
        assertEquals(4500, mainRoute.getRequestTimeoutMillis());

        assertEquals(3, mainRoute.getConditions().size());
        assertEquals(RouteCondition.of("header", "X-Env", "==", "canary"), mainRoute.getConditions().get(0));
        assertEquals(RouteCondition.of("header", "X-Region", "~=", "^us-(east|west)$"),
                mainRoute.getConditions().get(1));
        assertEquals(RouteCondition.of("query", "mode", "==", "fast"), mainRoute.getConditions().get(2));

        assertNull(mainRoute.getTargetUrl());
        assertEquals(List.of(
                "http://pay-v1.finance.svc.cluster.local:8080|85",
                "http://pay-v2.finance-canary.svc.cluster.local:8081|15"),
                mainRoute.getTargetUrls());

        // 确认权重灰度目标可被 StaticUpstreamCluster 准确解析
        List<ServiceInstance> instances = StaticUpstreamCluster.resolve(mainRoute);
        assertEquals(2, instances.size());
        assertEquals(85, instances.get(0).getWeight());
        assertEquals(15, instances.get(1).getWeight());

        // 确认 RequestHeaderModifier + URLRewrite 产物可直接被内置 header-rewrite 插件编译
        Map<String, Object> headerRewriteCfg = mainRoute.getPlugins().get(HeaderRewritePluginFactory.NAME);
        assertNotNull(headerRewriteCfg);
        @SuppressWarnings("unchecked")
        Map<String, String> setMap = (Map<String, String>) headerRewriteCfg.get("set");
        assertEquals("rover", setMap.get("X-Gateway"));
        assertEquals("internal-pay.svc", setMap.get("Host"));
        assertEquals(List.of("/v1/pay", "/v2/pay"), headerRewriteCfg.get("uriPrefix"));
        assertNotNull(new HeaderRewritePluginFactory().create(headerRewriteCfg));

        RouteConfig exactRoute = validated.get(1);
        assertEquals("=/v1/pay/ping", exactRoute.getBusinessPrefix());
        assertEquals(List.of("GET"), exactRoute.getMethods());
    }

    @Test
    void filtersHttpRouteByGatewayParentRefAndSupportsReplaceFullPath() throws Exception {
        String httpRouteJson = """
                {
                  "metadata": { "name": "rewrite-full", "namespace": "default" },
                  "spec": {
                    "parentRefs": [ { "name": "other-gw" } ],
                    "rules": [
                      {
                        "filters": [
                          {
                            "type": "URLRewrite",
                            "urlRewrite": {
                              "path": { "type": "ReplaceFullPath", "replaceFullPath": "/internal/entry" }
                            }
                          }
                        ],
                        "backendRefs": [ { "name": "backend", "port": 8080 } ]
                      }
                    ]
                  }
                }
                """;
        K8sRouteTranslator strict = new K8sRouteTranslator(
                K8sSyncSettings.builder().gatewayName("rover-gw").build());
        assertTrue(strict.translateHttpRoute(MAPPER.readTree(httpRouteJson)).isEmpty());

        K8sRouteTranslator open = new K8sRouteTranslator(K8sSyncSettings.builder().build());
        List<RouteConfig> routes = open.translateHttpRoute(MAPPER.readTree(httpRouteJson));
        assertEquals(1, routes.size());
        Map<String, Object> headerCfg = routes.get(0).getPlugins().get(HeaderRewritePluginFactory.NAME);
        assertEquals(List.of("^.*$", "/internal/entry"), headerCfg.get("regexUri"));
        assertNotNull(new HeaderRewritePluginFactory().create(headerCfg));
    }
}
