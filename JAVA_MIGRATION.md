# CineAgent Java 运行手册

## 服务边界

Spring Boot 负责登录注册、评分、收藏、观影记录、认证推荐缓存、索引任务接口、会话与偏好管理，以及有界工具调用。Python 负责模型计算、片库证据校验、DeepSeek 传输和历史预算账本，并提供片库、游客等兼容接口。共享 PostgreSQL、Redis 和 Elasticsearch。默认保留 Python 索引 Worker，Java Worker 已独立验证，可选部署。

## 启动

准备 JDK 21、Maven、Docker Desktop 和 PowerShell。先按 [复现手册](REPRODUCE.md) 准备数据、模型和原有运行栈并完成数据库迁移。运行栈须使用本仓库版本的 Python 计算和工具桥接接口。使用运行栈目录替换命令中的示例路径。

```powershell
mvn --batch-mode -f java-backend/pom.xml verify
./scripts/start_java_migration.ps1 -RuntimeRoot 'D:\work try\cineagent' -UseBuiltJar -UseJavaGateway
Invoke-RestMethod http://127.0.0.1:13000/health
```

首页使用 `http://127.0.0.1:13000/`，对话页面使用 `http://127.0.0.1:13000/chat`。健康接口应返回 `cineagent-java`。调试时 Java 直连端口为 18080。省略 `-UseJavaGateway` 可先并行启动；恢复原路由可用原项目的 Compose 配置重建 Vue 前端。启用 Java Worker 时，设置 `CINEAGENT_JAVA_OPTIONS=-Dcineagent.java-worker=true` 后重建 Java 容器，并停用旧的索引 Worker 及其派发进程。

## 验收

```powershell
$env:CINEAGENT_TEST_BASE='http://127.0.0.1:13000'
python scripts/check_java_gateway.py
python scripts/check_java_chat.py 'D:\work try\cineagent'
python scripts/check_java_migration.py 'D:\work try\cineagent'
```

脚本默认走离线对话，使用合成数据。实际验收覆盖 Vue 路由与静态资源、登录和权限、八路并发幂等写入、缓存命中与行为版本失效、偏好撤销删除、跨会话记忆、反馈与请求重放。停用 Python 任务进程后，Java Worker 独立完成了一次 Elasticsearch 索引任务。另使用一条合成请求验收真实 DeepSeek，经 Java 编排共调用模型两次，返回六部库内电影，无降级。历史 Python 版的压测与对话评测指标适用于当时的实验版本。
