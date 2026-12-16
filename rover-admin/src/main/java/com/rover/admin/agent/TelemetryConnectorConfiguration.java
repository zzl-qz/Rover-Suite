package com.rover.admin.agent;

import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.runtime.connector.TelemetryConnectors;
import com.rover.agent.runtime.connector.TelemetrySource;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 装配只读外部遥测连接器，限制在当前受控资源命名空间内运行。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TelemetryConnectorConfiguration.Properties.class)
public class TelemetryConnectorConfiguration {

    @ConfigurationProperties("rover.agent.telemetry")
    public record Properties(List<TelemetrySource> sources, TelemetryConnectors.Limits limits) {
        @Override
        public String toString() {
            return "TelemetryProperties[redacted]";
        }
    }

    @Bean(destroyMethod = "close")
    public TelemetryConnectors telemetryReadPort(Properties properties, RouteControlPort control) {
        return new TelemetryConnectors(
                properties.sources(),
                properties.limits(),
                control.resourceNamespace());
    }
}
