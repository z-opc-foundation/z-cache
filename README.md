# z-cache

> RESP2 兼容的分布式内存缓存 —— Java 8 · Netty 4.1 · Spring Boot 2.7；本组织 `z-boot-parent` 消费的试点仓。

z-cache 用 Java + Netty 实现了一个走 Redis 协议（RESP2）的内存数据服务：任何 RESP 客户端（Jedis / Lettuce /
redis-cli / GUI）零修改即可连。它要解决的不是"再造一个 Redis 的每个特性"，而是把**缓存 + 数据结构 + 持久化 +
分布式锁**这些一人公司基座天天要用的能力，收到一个能进 Maven Central、能被 `z-boot-parent` 统一装配、
文档说中文的轻量件里。它在保留轻量件定位的同时，补齐了 **Lua 脚本原子执行** 与 **Cluster 分片路由**（16384 槽 / CRC16-XMODEM / hash tag / MOVED+ASK / CROSSSLOT），
HyperLogLog、Geo 与自动故障转移仍不在范围内 —— 下面「命令支持」逐条写清了做到了哪一格。

---

## 📋 基本信息

| 字段 | 值（均来自实测） |
|------|------|
| **仓库** | `z-cache` |
| **Maven 坐标** | `io.github.yuku123:z-cache`（根聚合 POM，`packaging=pom`） |
| **当前版本** | `1.3.7`（根 POM 用直接 `<version>`，**不是** `${revision}` CI-friendly 占位） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.6`（`<relativePath/>` 留空：parent 在 repo1，不在磁盘） |
| **Maven Central** | 实测 `z-cache` 及 5 个子件在 `1.3.7` 与 `1.3.5` 均可从 repo1 取到（`.pom` HTTP 200；不存在版本回 404）。见下方「版本链」关于 CHANGELOG 仍标 Unreleased 的账目漂移 |
| **默认端口** | `6379`（`RedisServer.DEFAULT_PORT`）；默认**只 bind `127.0.0.1`**，对外服务需显式 `--host 0.0.0.0` |
| **数据库数** | 16（`MemoryStore.DEFAULT_DB_COUNT`） |
| **运行口径** | Java 17（`maven.compiler.release=17`，JDK9+ 强制；Docker 用 `eclipse-temurin:8`）· Spring Boot 3.3.13 · Netty 4.1.138.Final |
| **最近更新** | 2026-09-30 |

---

## 🧭 版本链（z-boot-parent 试点）

本仓是全组织迁移到 `z-boot-parent` 消费入口的试点，版本链三层，逐层实测：

- **parent**：`io.github.yuku123:z-boot-parent:1.2.6`（repo1 可读，实测 200）。它负责 Java 8 的
  pluginManagement、第三方地板与兄弟仓权威表。
- **floor（地板）**：第三方版本口径已并进 `z-boot-parent` 自身（`z-boot-dependencies` 文件夹随 2026-10-08 火车制拓扑退役）。
- **fleet（舰队表）**：兄弟仓对外版本权威表也已并进 `z-boot-parent` 的 `dependencyManagement`（`z-boot-fleet` 文件夹同期退役）。

本仓 POM **只保留与地板有意不同的一格** —— `<log4j2.version>2.17.2</log4j2.version>`：地板给的是 2.25.4，
但 `spring-boot-starter-log4j2`（随 Spring Boot 2.7.18）带的 `log4j-core/slf4j-impl/jul` 全是 2.17.2，
本仓把 `log4j-api/core/jul/slf4j-impl` 四条按坐标逐个压回 2.17.2 求"零漂移"。`netty`（4.1.138.Final）与
`z-util`（1.0.13）的属性已删除，改由 parent 的 `dependencyManagement` 供给。

一个坑（已在本 POM 注释钉死）：fleet 里 `z-cache` 那一格钉的是 repo1 上最新的 **1.3.5**，继承来的 DM 会
改写**传递依赖**，导致 `z-cache-server` 的 shade fat jar 把 1.3.5 的 `z-cache-common` 字节码打进 1.3.7 包里。
修法是在根 POM 的 `dependencyManagement` 把 5 个自家模块逐个钉 `${project.version}`。

> 账目漂移提示：`CHANGELOG.md` 顶部仍写 `## [1.3.7] - Unreleased`，而 repo1 实测已能取到 1.3.7 的 pom。
> 本 README 只陈述**实测到的 Central 状态**（1.3.7 在架），不沿用 CHANGELOG 那句过期标签。

---

## 🎯 能力清单

每条都能对应到 `src/main` 里的类或命令处理器：

| 能力 | 落点 | 状态 |
|------|------|------|
| RESP2 服务端 / 命令路由 | `z-cache-core` `RedisServer` · `ZCacheServerMain` · `command/CommandHandler` | ✅ 就绪 |
| 数据结构 String/List/Hash/Set/ZSet/Stream | `core/storage/MemoryStore`（`DataType` 枚举六型） | ✅ |
| Bitmap 位操作（`GETBIT/SETBIT/BITCOUNT/BITPOS/BITOP`） | `CommandHandler`（建在 String 键上，与 Redis 同形） | ✅ |
| HyperLogLog（`PF*`）/ Geo（`GEO*`） | — | ❌ 未实现 |
| TTL（毫秒）+ 淘汰 + 16 库 | `MemoryStore` | ✅ |
| 事务 `MULTI/EXEC/DISCARD/WATCH/UNWATCH` | `CommandHandler` | ✅ |
| Pub/Sub 含 `PSUBSCRIBE` 通配符 | `CommandHandler` · `common/protocol/RedisGlob`（与 `KEYS`/`SCAN`/`HSCAN`/`SSCAN`/`ZSCAN` 同一条 glob） | ✅ |
| Stream 消费组 `XADD/XREAD/XREADGROUP/XACK/XPENDING/XGROUP/XINFO/XRANGE/XLEN/…` | `CommandHandler` | ✅（`XCLAIM`/`XAUTOCLAIM` ❌ 未实现；`XPENDING` 仅汇总形态） |
| RDB 快照 + AOF 持久化（fsync 三档 `always/everysec/no`） | `core/persistence/RdbPersistence` · `AofPersistence` · 命令 `SAVE/BGSAVE/LASTSAVE/BGREWRITEAOF` | ✅ 真正落盘/重放 |
| 分布式锁（客户端 API） | `z-cache-client` `lock/DistributedLock(Impl)` · `LockWatchdog` | ✅ 基于 `SET NX PX` + 服务端 Lua 原子解锁/续约（`EVAL` 走 `unlock.lua`/`renew.lua`），Watchdog 续约、fencing token；仅对无 Lua 老服务端保留 GET+DEL fallback |
| Lua 脚本 `EVAL/EVALSHA/SCRIPT` | `z-cache-core` `script/LuaScriptEngine` · `CommandHandler` | ✅ LuaJ 5.1 沙箱、KEYS/ARGV、`redis.call/pcall/error_reply/status_reply/sha1hex`、5 秒超时、脚本缓存与 SHA 校验 |
| 运维 `INFO/CLIENT/CONFIG/SLOWLOG/MONITOR/DEBUG/TIME/ECHO/PING` | `CommandHandler` | ✅（`CONFIG` 仅 GET/SET 且只认 AOF 自动挡两条旋钮名，其余回 `Unsupported CONFIG parameter`） |
| Cluster 分片（16384 槽 / MOVED / ASK / CROSSSLOT） | `z-cache-common` `cluster/ClusterHash` · `ClusterKeys`；`z-cache-core` `cluster/ClusterState` · `CLUSTER` 子命令；`z-cache-client` `cluster/ZCacheClusterClient` | ✅ CRC16-XMODEM + hash tag、槽归属与迁移/导入状态、`ASKING`、客户端拓扑缓存与重定向重试；静态 `CLUSTER MEET` 同步 NODES，不含 Gossip 心跳/自动故障转移 |
| Spring Boot Starter | `z-cache-spring-boot-starter` `ZCacheAutoConfiguration` · `ZCacheTemplate` · `ZCachePool` | ✅ `z.cache.enabled=true` 时装配 |

---

## 🏗️ 项目结构

```
z-cache/
├── pom.xml                     # 根聚合 POM：继承 z-boot-parent:1.2.6，版本 1.3.7，log4j2 压回 2.17.2
├── z-cache-common/             # 16 个 src/main 类：协议编解码、RedisGlob、Cluster 槽计算/键提取、共享类型（不引日志实现）
├── z-cache-core/               # 29 个类：存储引擎 MemoryStore、RESP 服务端 RedisServer/ZCacheServerMain、
│                               #   命令处理 CommandHandler、Lua 脚本引擎、Cluster 状态、持久化 RdbPersistence/AofPersistence
├── z-cache-client/             # 17 个类：ZCacheClient（同步/异步）、pool/ZCachePool、lock/* 分布式锁、cluster/ZCacheClusterClient
├── z-cache-server/             # 2 个类：Main（委托 core.ZCacheServerMain）+ HealthCheck；maven-shade 打 fat jar
├── z-cache-spring-boot-starter/# 6 个类：ZCacheProperties/ZCacheAutoConfiguration/ZCacheTemplate/ZCacheEmbeddedServerConfig/CacheHostAutoConfiguration/CacheProxyController
├── Dockerfile                  # 多阶段 maven:temurin-8 → temurin-8-jre，EXPOSE 6379，非 root（uid 10001）
├── docker-compose.yml          # 本地构建 image z-cache:latest，端口 ${ZCACHE_PORT:-6379}:6379
├── CHANGELOG.md                # 逐版本详细变更（本 README 不复制其中的探针级叙述）
└── _doc/                       # 文档，见文末「文档目录」
```

5 个模块**都在 reactor、都没有 `maven.deploy.skip`**，因此都会随 `-P central` 发布到 Maven Central
（与上面 Central 实测一致：6 个坐标 1.3.7 全在架）。`z-cache-server` 是 `maven-shade-plugin` 打出的
可执行 fat jar，`<finalName>` 固定为 `z-cache-server`，产物是 `target/z-cache-server.jar`（**不带版本号后缀**）。

---

## 🔧 技术栈

| 层级 | 技术（来自 pom 实测） |
|------|------|
| 语言 / 运行时 | Java 17（全组织口径；JDK9+ 用 `release 8` 卡死，Docker 基镜像 `eclipse-temurin:8-jre`） |
| 网络 | Netty 4.1.138.Final（版本走 `z-boot-parent` 自带地板，本仓不再自钉） |
| 日志 | Log4j2 **2.17.2**（本仓有意压回，理由见「版本链」；只有一个日志家族，`logback`/`slf4j` 已整批撤出） |
| 序列化 | `z-util-serialize-core` / `z-util-serialize-schema`（版本走 fleet） |
| Spring 集成 | Spring Boot 2.7.18（`spring-boot-autoconfigure`，starter 用） |
| 测试 | JUnit 5.10 · Mockito 4.11 |
| 构建 | Maven · `flatten-maven-plugin:1.5.0`（`oss` 模式剥 parent，常开）· `maven-shade-plugin:3.5.3` |

---

## 🚀 快速开始

### 编译

```bash
mvn clean install -DskipTests
```

第三方版本一律由 `z-boot-parent:1.2.6` 供给（第三方地板与兄弟仓权威表均已并入 parent 自身），
模块 POM 不应再出现字面版本钉；若报找不到版本，先确认本地/镜像能解析到 `io.github.yuku123:z-boot-parent:1.2.6`。

### 起一台服务端（RESP over TCP）

```bash
# 默认只监听 127.0.0.1:6379；要对外服务显式给 --host
java -jar z-cache-server/target/z-cache-server.jar --host 127.0.0.1 --port 6379
```

启动参数：`--host` / `--port` / `--data-dir` / `--max-entries` / `--password` / `--password-file` / `--cluster-enabled yes|no` / `--help`。
同名配置也认系统属性 `-Dzcache.host` / `-Dzcache.data-dir` / `-Dzcache.password` / `-Dzcache.cluster-enabled`，以及环境变量
`ZCACHE_HOST` / `ZCACHE_PORT` / `ZCACHE_DATA_DIR` / `ZCACHE_MAX_ENTRIES` / `ZCACHE_PASSWORD` / `ZCACHE_PASSWORD_FILE`。
`--data-dir` 一给即开持久化（AOF/RDB）。**未设口令时启动会 WARN**：`127.0.0.1` 之外的地址裸奔 6379 = 整库可读写。

冒烟：

```bash
redis-cli -h 127.0.0.1 -p 6379 SET hello world   # OK
redis-cli -h 127.0.0.1 -p 6379 GET hello          # "world"
```

### 作为依赖引入（Java 客户端 / Spring Boot）

```xml
<dependency>
    <groupId>io.github.yuku123</groupId>
    <artifactId>z-cache-spring-boot-starter</artifactId>
    <version>1.3.7</version>
</dependency>
```

```yaml
# application.yml —— z.cache.enabled 默认 false，必须显式置 true 才装配客户端
z:
  cache:
    enabled: true
    host: 127.0.0.1
    port: 6379
    database: 0
    pool-max-size: 16          # 注意键名是 pool-max-size（旧 README 写的 pool.max-active 并不存在）
    connect-timeout: 5s
    read-timeout: 5s
    # password 建议经 ZCACHE_PASSWORD / 配置中心注入，勿写进 yml
```

可注入的 Bean：`ZCacheClient`（自动 `connect()`）、`ZCacheTemplate`、`ZCachePool`、`ZCacheClientConfig`，
全部 `@ConditionalOnProperty(prefix="z.cache", name="enabled", havingValue="true")`。

---

## 📖 命令支持

完整命令面（`CommandHandler` 的 switch 实测）覆盖 Key/String/Hash/List/Set/ZSet/Stream/Pub-Sub/TX/持久化/运维。
逐版本行为与"与上游 Redis 的差集"（`WRONGTYPE` 口径、确认帧形状、`QUIT` 由服务端关连接、AOF 自动挡旋钮、
`TIME`/`SLOWLOG`/`CLIENT LIST` 真实化等探针级结论）在 [`CHANGELOG.md`](CHANGELOG.md) 里逐条记录，本表只做能力级归纳：

| 类别 | 代表命令 | 状态 |
|------|----------|------|
| Key | `SET GET DEL EXISTS TYPE KEYS SCAN EXPIRE TTL PERSIST RENAME DBSIZE FLUSHALL SELECT MOVE TOUCH` | ✅ 六种类型均可挂过期 |
| String | `SETEX PSETEX SETNX GETSET APPEND STRLEN GETRANGE SETRANGE INCR(BY/FLOAT) DECR(BY) MSET MGET` | ✅ 错类型读写如实回 `WRONGTYPE` |
| Bitmap | `GETBIT SETBIT BITCOUNT BITPOS BITOP` | ✅ 建在 String 上 |
| Hash | `HSET HGET HMSET HMGET HDEL HGETALL HKEYS HVALS HLEN HEXISTS HINCRBY(HFLOAT) HRANDFIELD HSCAN` | ✅ |
| List | `LPUSH RPUSH LPOP RPOP LRANGE LLEN LSET LTRIM LINDEX LINSERT LREM LMOVE BLPOP BRPOP RPOPLPUSH BRPOPLPUSH` | ✅ |
| Set | `SADD SREM SMEMBERS SISMEMBER SCARD SINTER(SDIFF/SUNION)(STORE) SPOP SRANDMEMBER SMOVE SSCAN` | ✅ |
| ZSet | `ZADD ZRANGE(ZREVRANGE) ZRANGEBYSCORE ZRANK ZREVRANK ZINCRBY ZCOUNT ZLEXCOUNT ZSCORE ZRANDMEMBER ZSCAN` | ✅ `ZSCAN` 负载 `member,score` 成对 |
| Stream | `XADD XLEN XDEL XRANGE XREVRANGE XREAD XREADGROUP XACK XPENDING XGROUP XINFO XSETID XTRIM` | ✅ `XCLAIM/XAUTOCLAIM` ❌ |
| Pub/Sub | `PUBLISH SUBSCRIBE UNSUBSCRIBE PSUBSCRIBE PUNSUBSCRIBE PUBSUB CHANNELS NUMSUB NUMPAT` | ✅ `PSUBSCRIBE` 走 `RedisGlob` |
| 事务 | `MULTI EXEC DISCARD WATCH UNWATCH` | ✅ WATCH 中止判据已修正 |
| 持久化 | `SAVE BGSAVE LASTSAVE BGREWRITEAOF` | ✅ 真正落盘 / 启动重放 |
| 运维 | `INFO MONITOR CLIENT CONFIG SLOWLOG DEBUG TIME ECHO PING` | ✅（`CONFIG` 只认 AOF 两条旋钮名） |
| Lua | `EVAL EVALSHA SCRIPT LOAD/EXISTS/FLUSH/KILL` | ✅ 服务端 LuaJ 沙箱执行，默认 5 秒超时；禁止嵌套/阻塞/管理命令 |
| Cluster | `CLUSTER KEYSLOT/MYID/INFO/NODES/SLOTS/ADDSLOTS/DELSLOTS/ADDSLOTSRANGE/DELSLOTSRANGE/SETSLOT/COUNTKEYSINSLOT/GETKEYSINSLOT/MEET` + `ASKING` | ✅ 槽路由与 MOVED/ASK/CROSSSLOT 重定向；含静态 MEET 拓扑同步 |

---

## 🧪 测试

```bash
mvn test
```

- `z-cache-client` 的测试由 [`_doc/003_script/run-client-tests.sh`](_doc/003_script/run-client-tests.sh) 驱动，
  自带一台真服务端跑集成用例（不再"探测 6379 没人就整类跳过"）。
- `z-cache-core` 的 RESP 行为对齐测试以"与真实 Redis 参照实例逐格对原文"为判据；若干期望表/探针脚本落在
  `~/.cache/zcache_gauges/…`（**仓外**，非源码），跑测需要参照实例与这些量具，缺失时相关用例无法自证。
- 本仓**未**在此任务里跑过完整 `mvn test`（构建耗时且非本次要求）；上述能力级状态以 POM/源码/`CHANGELOG.md` 实测归纳为准。

---

## 🐳 部署

> 本仓**没有 k8s 清单**（旧 README 指向 `../../../k8s/z-cache.yaml` 系断链，实际不存在）；对外发布走 Maven Central，
> 容器走下面的本地 `Dockerfile`。

`Dockerfile` 是多阶段构建：`maven:3.9.9-eclipse-temurin-8` 里 `mvn -N install` 后
`-pl z-cache-server -am package`，运行层是 `eclipse-temurin:8-jre`，产物 `/app/z-cache-server.jar`，
以 uid 10001 非 root 运行，`EXPOSE 6379`，`HEALTHCHECK` 调 `com.zifang.z.cache.server.HealthCheck`。
`CMD` 把 `ZCACHE_HOST/PORT/MAX_ENTRIES/PASSWORD_FILE/DATA_DIR` 翻译成 `--host/--port/…` 参数。

```bash
# 本地构建并起（compose 用 org 根做 context、z-cache/Dockerfile 做 Dockerfile）
docker compose up -d --build
# 自定义宿主端口 / 镜像名 / 内存
ZCACHE_PORT=6380 ZCACHE_MEMORY_LIMIT=1g docker compose up -d --build
```

发布脚本在 [`_doc/003_script/`](_doc/003_script/)：`build.sh`、`package.sh`、
`deploy_maven_center.sh`（一键发 Central）、`install-settings.sh`（写凭证进 `~/.m2/settings.xml`）。
集群模式（规划）的运维手册见 [`_doc/002_deploy/01-cluster-mode-ops.md`](_doc/002_deploy/01-cluster-mode-ops.md)。

---

## 📄 License

MIT License，全文见根 [`LICENSE`](LICENSE)（`Copyright (c) 2026 z-opc-foundation`）；根 POM `<licenses>` 亦声明 MIT。

---

## 文档目录

本项目文档统一收口在 [`_doc/`](_doc/) 下（依据
[`z-opc-foundation-lead/008_组织规范/002_项目文档收口规范.md`](../z-opc-foundation-lead/008_组织规范/002_项目文档收口规范.md)，
根路径只留本 `README.md`）。以下链接逐个对应磁盘真实文件，并按"它到底是什么"如实归类：

- [`_doc/001_arch/`](_doc/001_arch/) —— 架构与设计：
  - [`00-overview.md`](_doc/001_arch/00-overview.md) —— 项目总览：5 个模块的职责边界、RESP2 命令面做到哪一格、存储引擎与 16 库、
    RDB/AOF 持久化、分布式锁的 Lua 原子解锁、Lua 脚本与 Cluster 分片、嵌入式缓存、Spring Boot starter 的配置与 Bean、部署形态与源码包树
  - [`01-module-structure.md`](_doc/001_arch/01-module-structure.md) —— 模块结构与命令清单
  - [`08-design.md`](_doc/001_arch/08-design.md) —— DistributedLock API / Watchdog 设计稿（Lua 解锁/续约已由服务端 EVAL 原子实现，无 Lua 服务端才回退 GET+DEL）
  - [`09-selection.md`](_doc/001_arch/09-selection.md) —— Redisson vs 自研选型调研
  - [`10-selection-cluster.md`](_doc/001_arch/10-selection-cluster.md) —— 一致性哈希 vs 16384 槽调研（2.0.0 规划）
  - 测试产物（**非架构文档**，如实标注）：
    [`01-test-readme.md`](_doc/005_testing/01-test-readme.md)（z-cache-client 测试模块说明）、
    [`02-test-report.md`](_doc/005_testing/02-test-report.md)（覆盖率报告）、
    [`03-test-status.md`](_doc/005_testing/03-test-status.md)（全模块测试状态）
- [`_doc/002_deploy/`](_doc/002_deploy/) —— 部署：
  - [`01-cluster-mode-ops.md`](_doc/002_deploy/01-cluster-mode-ops.md) —— 面向 1.3.0/2.0.0 目标的运维手册
- [`_doc/003_script/`](_doc/003_script/) —— 构建 / 发布 / 测试脚本：
  - [`build.sh`](_doc/003_script/build.sh) · [`package.sh`](_doc/003_script/package.sh) ·
    [`deploy_maven_center.sh`](_doc/003_script/deploy_maven_center.sh) ·
    [`install-settings.sh`](_doc/003_script/install-settings.sh) ·
    [`run-client-tests.sh`](_doc/003_script/run-client-tests.sh) ·
    [`verify_central.sh`](_doc/003_script/verify_central.sh)
- [`_doc/006_release/`](_doc/006_release/) —— 发布审计：
  - [`01-audit-pre-release-1.3.0.md`](_doc/006_release/01-audit-pre-release-1.3.0.md) —— 1.3.0 发布前合规审计报告
- 命令级测试电池记录：[`_doc/005_testing/battery20.txt`](_doc/005_testing/battery20.txt) —— RESP 命令序列原文（`HSET`/`HINCRBYFLOAT` 等），是测试输入而非文档正文

> 说明：旧 README 曾把上面那份审计报告挂在 `_doc/004_skill/` 名下，并称"`_doc/004_skill/` 已在"。
> 实测该目录**并不存在**，审计报告实际落在 `_doc/006_release/`，本目录已据实更正（`004_skill` 槽位按需不建）。

_Maintained by the z-opc-foundation organization._

---

<!-- z-opc-foundation-sibling-registry:v1 -->
<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 93 仓，含私有仓；口径 2026-12-30 实读 lead 兄弟仓清单）。
> 产品成线后迁出本组织的仓（z-biz-erp / z-biz-rpa 迁入 [z-biz](https://github.com/orgs/z-biz) 组织）不在本清单内；已退役仓（z-agent-proxy / z-kb / z-ontology）迁至 [z-trash](https://github.com/z-trash) 组织 archived 只读。总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-arthas](https://github.com/z-opc-foundation/z-arthas) | 纯 z-util 生态的 Java 在线诊断工具（对标 Arthas；原名 arthas，2026-12-24 正名）——attach 运行中 JVM，watch/trace/stack/monitor/tt/jad/dump/redefine/mc/ext；1.5.0 纯反射接入 z-jvm guest VM |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-beat](https://github.com/z-opc-foundation/z-beat) | 轻量服务端日志采集代理（Z-BEAT）——按 z-observer 帧协议采集上报，配 z-observer / z-olap 消费 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 **（本仓）** |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-chaos](https://github.com/z-opc-foundation/z-chaos) | 纯 z-util 生态的 Java 混沌工程/故障注入工具（对标 ChaosBlade 的 JVM 方法级注入面）——attach 运行中 JVM，不改代码不重启，对指定类/方法注入延迟/异常/返回空值/比例抽样故障，destroy/reset 秒级回滚字节码 |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-community](https://github.com/z-opc-foundation/z-community) | 社区线——技术社区/学习专栏/市场资源（自 z-team-org-community 独立成仓） |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-coord](https://github.com/z-opc-foundation/z-coord) | 分布式协调基础层（Raft 共识 + MVCC KV + Lease + Watch + Txn + 选主/锁/服务注册 recipe）——对标 etcd/ZooKeeper 内核，z-opcs/z-rpc 已依赖 |
| [z-crm](https://github.com/z-opc-foundation/z-crm) | 客户关系管理（CRM）——客户/联系人/商机/跟进/线索/合同/回款/任务/工单 9 表 + 总览统计，一个依赖拿到全套 `/api/crm/**` 与 `/z-crm/*` 前端面 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-db](https://github.com/z-opc-foundation/z-db) | 自研 Java 17 嵌入式关系型数据库——SQL/索引/事务/WAL+快照持久化 + JDBC 驱动 |
| [z-depot](https://github.com/z-opc-foundation/z-depot) | 自研制品仓库——Maven/npm/OCI 镜像与通用制品托管，替代外部 Nexus（2026-12-30 建仓并推送骨架） |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-docdb](https://github.com/z-opc-foundation/z-docdb) | 轻量嵌入式文档数据库（JSON 文档 + 过滤器 + 更新算子 + 二级索引 + 聚合）——存储引擎复用 z-util-kv，零第三方运行时依赖 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-erp](https://github.com/z-opc-foundation/z-erp) | 进销存（ERP）全栈独立仓——物料/供应商/仓库/库存/采购/销售/退货/调拨/盘点 17 表 + 总览，出入库校验库存走事务回滚（⚠ 2026-11-18 旧 z-erp 迁入 z-biz 更名 z-biz-erp；本仓为 2026-12-19 同名重建新仓，与旧仓无共同历史） |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-fms](https://github.com/z-opc-foundation/z-fms) | 新制造财务管理系统（FMS）——总账/凭证/科目/账簿/结账/应收应付/往来/资金/费用/成本/固定资产/工资/预算/发票税务/报表/分析/驾驶舱 16 域 + z-meta 元数据仓，`/api/fms/**` 与 `/z-fms/*` |
| [z-frontend-chart](https://github.com/z-opc-foundation/z-frontend-chart) | 平台共享图表包 @yuku123/z-frontend-chart——自研零依赖 Canvas 2D 引擎（16 类图型）+ ECharts 适配层 + ChartOption 契约（2026-12-19 自 z-frontend-render 隔离；0.3.0 图型大扩展） |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 【已抛弃·不克隆】代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询（CEO 2026-12-16 口径已抛弃，能力归 z-cognition 承接） |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-jvm](https://github.com/z-opc-foundation/z-jvm) | 用 Java 写的迷你 JVM——自研类加载 + 字节码解释器 + 宿主互操作；1.1.0 带 guest 诊断桥（可被 z-arthas attach 观测与热替换） |
| [z-kv](https://github.com/z-opc-foundation/z-kv) | 自研 Java 17 嵌入式有序 KV 引擎——LSM-Tree/WAL/SSTable/Bloom 过滤/快照/写批/分级压缩，零第三方运行时依赖（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-laya](https://github.com/z-opc-foundation/z-laya) | 本地决策模型服务与语料/训练管理台——Jev 兼容的结构化判定（choice/score/noul 带概率），自养语料与模型（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-olap](https://github.com/z-opc-foundation/z-olap) | 自研 Java 17 嵌入式列式分析与日志数仓——时间分区/WAL/列式压缩段 + SQL 分析查询 + 保留与压缩 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-rtc](https://github.com/z-opc-foundation/z-rtc) | 生产级实时音视频基础层（WebRTC 信令 + SDP/ICE 协商 + SFU 房间转发 + 媒体轨道模型）——对标 LiveKit/Janus 传输面，JDK 17 + Netty，与 z-voice-demo（ASR/TTS 对话）分工不重叠 |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-search](https://github.com/z-opc-foundation/z-search) | 自研 Java 17 全文检索与分析引擎——ES 风格 REST API + 控制台 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 安全线缝合层（原名 z-biz-security，2026-12-15 正名）——场景化策略注册 + 四段流水线缝合与拦截判定 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕（数据安全线留痕段）——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略（原 z-audit，2026-12-21 核实 org 内已更名） |
| [z-security-baseline](https://github.com/z-opc-foundation/z-security-baseline) | 终端基线合规引擎（终端安全线预防面）——规则库 + 只读探针 + 判定 + 评分 + 报告 + CLI |
| [z-security-cloud](https://github.com/z-opc-foundation/z-security-cloud) | 云安全态势与权限治理工作台（安全线云原生面）——CSPM 配置检查 + CIEM 权限治理 + 暴露路径 |
| [z-security-compliance](https://github.com/z-opc-foundation/z-security-compliance) | 安全合规与治理工作台（安全线编排系统）——等保2.0/ISO27001 控制项 → 跨仓证据 → 四态评估 + 差距分析 |
| [z-security-detect](https://github.com/z-opc-foundation/z-security-detect) | 端点检测引擎（终端安全线判别面）——规则库 + 条件求值 + 窗口阈值 + 告警抑制 |
| [z-security-forensics](https://github.com/z-opc-foundation/z-security-forensics) | 终端取证引擎（终端安全线复盘面）——证据链 + 时间线 + 可核验取证包 |
| [z-security-llm](https://github.com/z-opc-foundation/z-security-llm) | LLM 应用安全守卫与评测工作台（安全线 AI 攻击面）——四点位护栏 + 工具分级策略 + 红队评测 |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎（数据安全线脱敏段）——按敏感命中位置遮蔽，策略即数据（原 z-mask，2026-12-21 核实已更名） |
| [z-security-network](https://github.com/z-opc-foundation/z-security-network) | 网络安全策略审计台（安全线网络面）——规则表审计 + 遮蔽/冗余 + 推断暴露面 + 分段合规 |
| [z-security-redteam](https://github.com/z-opc-foundation/z-security-redteam) | 紫队与检测覆盖度工作台（安全线红队侧）——威胁画像 + 假设 + 覆盖度 + 检测工程待办 |
| [z-security-response](https://github.com/z-opc-foundation/z-security-response) | 响应处置引擎（终端安全线动手面）——剧本 + 审批闸 + 执行器 + 回滚 |
| [z-security-secret](https://github.com/z-opc-foundation/z-security-secret) | 凭据泄露检测台（安全线 secret 扫描面）——规则 + 掩码指纹 + 白名单 + 准入闸（不存原文不验活） |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎（数据安全线底座）——规则目录 + 可插拔识别器 + 分类分级（原 z-sense，2026-12-21 核实已更名） |
| [z-security-supplychain](https://github.com/z-opc-foundation/z-security-supplychain) | 软件供应链安全与准入工作台（安全线供应链面）——SBOM + 依赖漏洞 + 许可证 + 制品验签 + 准入闸 |
| [z-security-telemetry](https://github.com/z-opc-foundation/z-security-telemetry) | 终端采集与遥测引擎（终端安全线事实来源）——事件模型 + 5 类探测器 + 编排 + 去重 + NDJSON 导出 |
| [z-security-threatintel](https://github.com/z-opc-foundation/z-security-threatintel) | 威胁情报与狩猎工作台（终端安全线情报面）——IOC 库 + 导入校验 + 指标比对 + 狩猎 |
| [z-security-threatmodel](https://github.com/z-opc-foundation/z-security-threatmodel) | 威胁建模与风险评估工作台（安全线设计期）——DFD + STRIDE + 攻击树 + DREAD + 覆盖矩阵 |
| [z-security-vuln](https://github.com/z-opc-foundation/z-security-vuln) | 脆弱性管理工作台（安全线处置闭环）——漏洞/资产目录 + 状态机 + SLA + 例外到期 + 逾期复测 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎（数据安全线水印段）——显式文字/图片隐写/盲水印，三种技术成对「打+验」（原 z-watermark，2026-12-21 核实已更名） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-training](https://github.com/z-opc-foundation/z-training) | 培训线——课程/路径/考试/素材/视频/积分（自 z-team-org-learning 独立成仓并更名 training） |
| [z-tsdb](https://github.com/z-opc-foundation/z-tsdb) | 自研 Java 17 嵌入式时序数据库——标签索引/时间分区/WAL/列式压缩段 + 降采样聚合 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |
