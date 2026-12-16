/**
 * 大模型配置管理、主密钥加密存储与 {@code ChatClient} 路由网关层。
 *
 * <pre>
 *   AdminModelController (/api/agent/model/**)
 *     └─ AdminModelConfigService (配置校验、脱敏展示、连通性探活)
 *          ├─ ModelConfigStore + SecretCipher (AES-GCM 加密落盘 model.properties)
 *          └─ AdminChatModelGateway (实现 ChatModelGateway，按主模型/快速模型与场景超时构建
 *                                    DeepSeek / 智谱 / OpenAI 兼容 ChatClient，附带 ProviderIsolation)
 * </pre>
 */
package com.rover.admin.agent.model;
