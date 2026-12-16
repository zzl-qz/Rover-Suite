/**
 * 统一多后端数据库抽象层（默认内置 SQLite WAL，原生支持配置切换 MySQL / PostgreSQL / H2）：
 *
 * <pre>
 *   DatabaseType (SQLITE | MYSQL | POSTGRESQL | H2)
 *     → DatabaseConfig (不可变配置 + 路径/URL 解析)
 *     → RoverDataSource (HikariCP 连接池 + 方言初始化)
 *     → SqlDialect + SqlSchemaHelper (跨库 DDL / 索引 / 加列 / 备份适配)
 * </pre>
 */
package com.rover.common.db;
