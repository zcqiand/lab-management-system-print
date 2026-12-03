# =============================================================================
# lab-management-system-print — 生产镜像（springboot 家族形态，X19=5215）
#
#   builder  → maven:3.9-eclipse-temurin-21（Maven 3.9 + JDK 21；
#              aliyun 源由 pom.xml repositories 显式声明，零额外配置）
#   runtime  → eclipse-temurin:21-jre-jammy（ktor 同款：仓库无 -jre-slim
#              tag；缺 wget 须 apt 安装，HEALTHCHECK 探针依赖）
#
# 数据边界：无状态纯渲染——不连 PG 不存档（归档归消费方），镜像与 env
#           均无 DB 面。env 契约 = .env.example 全集 3 key
#           （SERVER_PORT + LAB_JWT_SECRET + LAB_JWT_ISSUER）。
#
# 端口：容器内 Tomcat 监听 SERVER_PORT=5215（Spring env relaxed binding，
#       host=container 单层映射，ADR-0018；X19 槽）。SERVER_PORT 不在镜像
#       内 ENV 兜底——fail-fast 键由 env-file 保证（suite 硬规则 §1）。
#
# 模板资产：30 件模板 + coords + NotoSerifSC 字体全打进 fat jar resources
#           （src/main/resources/print/），镜像自包含、无外挂数据卷。
#
# 探针（deploy-chain-fingerprints 总账三条在案）：
#   - wget -q -O /dev/null 真拉 GET（--spider 发 HEAD 假红，ktor 首航指纹）
#   - 地址用 127.0.0.1 字面量（busybox wget localhost→::1 指纹，2026-10-06）
#   - 探 /actuator/health（家族统一姿态；SecurityConfig 已 permitAll，
#     saas-springboot「探针 401 全红」教训在 pom 注释）
# =============================================================================

# ---------- Stage 1: builder ----------
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build

# 缓存友好的分层：先只拷 pom 跑依赖解析，再拷 src 打包
COPY pom.xml ./
RUN mvn -B -ntp -q dependency:go-offline || true

COPY src ./src
RUN mvn -B -ntp -q -DskipTests package \
 && cp target/lab-management-system-print-*.jar /build/app.jar

# ---------- Stage 2: runtime ----------
FROM eclipse-temurin:21-jre-jammy AS runtime
WORKDIR /app

# temurin jre-jammy 缺 wget，HEALTHCHECK 探 /actuator/health 需要
RUN apt-get update \
 && apt-get install -y --no-install-recommends wget ca-certificates \
 && rm -rf /var/lib/apt/lists/ \
 && useradd --system --uid 1001 --create-home print

COPY --from=builder /build/app.jar /app/app.jar

# JVM 堆上限参考 cgroup 内存限额（ktor 同款）；fat jar 只读
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"
ENV TZ=UTC

USER print

EXPOSE 5215

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:5215/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
