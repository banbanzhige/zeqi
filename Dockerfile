# syntax=docker/dockerfile:1.7
# 择栖（ZeQi）NAS / Linux 单卷 Docker 化多阶段构建镜像
# 阶段 1: Node 20 构建 Next.js 静态前端产物
# 阶段 2: JDK 21 打包 Spring Boot bootJar 并生成/校验 100% 脱敏纯净模板库
# 阶段 3: 轻量 JRE 21 + 中文字体（fonts-noto-cjk）运行时镜像，单卷持久化至 /data

# ==============================================================================
# Stage 1: Frontend static build (Next.js export -> src/main/resources/dist)
# ==============================================================================
FROM node:20-bookworm-slim AS frontend-builder

WORKDIR /workspace/front

RUN corepack enable

COPY front/package.json front/pnpm-lock.yaml front/pnpm-workspace.yaml ./
# pnpm 可能因忽略 sharp/unrs-resolver 构建脚本返回非零退出码，安装后显式校验 next 是否就绪
RUN (corepack pnpm install --frozen-lockfile || true) \
    && test -d node_modules/next

COPY front/ ./
RUN node node_modules/next/dist/bin/next build \
    && node scripts/copy-dist.mjs \
    && test -f /workspace/src/main/resources/dist/index.html

# ==============================================================================
# Stage 2: Backend bootJar build + sanitized template DB preparation
# ==============================================================================
FROM eclipse-temurin:21-jdk-jammy AS backend-builder

ARG ZEQI_TEMPLATE_URL=""
ARG ZEQI_TEMPLATE_RELEASE_VERSION=""

WORKDIR /workspace

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl unzip python3 ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# 先拷贝 Gradle 包装器与构建脚本，最大化依赖层缓存命中率
COPY gradlew gradle.properties settings.gradle build.gradle.kts ./
COPY gradle/ ./gradle/
RUN chmod +x ./gradlew \
    && ./gradlew dependencies --no-daemon || true

# 拷贝源码、模板脱敏/验签脚本与前端静态产物
COPY src/ ./src/
COPY scripts/BuildCleanTemplateDb.java scripts/SignUpdateManifest.java ./scripts/
COPY --from=frontend-builder /workspace/src/main/resources/dist ./src/main/resources/dist

# 打包 Spring Boot 可执行 JAR（前端已在 Stage 1 构建完成，跳过重复 buildFrontend）
RUN ./gradlew bootJar -x buildFrontend -x test --no-daemon \
    && cp "$(ls -1 build/libs/zeqi-*.jar | grep -v -- '-plain\.jar$' | head -n 1)" /workspace/zeqi.jar

# 准备并现场校验 100% 脱敏纯净模板库（app/template/zeqi.db）：
# - 默认从官方 GitHub Releases 拉取 update-manifest.json 与 .sig，强制校验 Ed25519 签名、文件大小与 SHA-256（fail-closed）；
# - 支持通过 --build-arg ZEQI_TEMPLATE_RELEASE_VERSION=<ver> 指定已签发版本，或 --build-arg ZEQI_TEMPLATE_URL=<url>（.zip / .db）指定镜像源；
# - 无论来源为何，一律经 BuildCleanTemplateDb.java 复检脱敏并断言所有个人数据表均为 0 行。
RUN bash -euo pipefail <<'EOF'
UPDATE_PUBLIC_KEY="94b5b312f441ff6cb719f09f798e38d416987d7d10690f15aae14a391156d56a"
mkdir -p /tmp/tpl /tmp/tpl-cp /workspace/template

if [ -n "${ZEQI_TEMPLATE_URL}" ]; then
  echo "[docker-build] 从自定义地址下载模板库: ${ZEQI_TEMPLATE_URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 "${ZEQI_TEMPLATE_URL}" -o /tmp/tpl/download.bin
  if unzip -tq /tmp/tpl/download.bin >/dev/null 2>&1; then
    unzip -p /tmp/tpl/download.bin app/template/zeqi.db > /tmp/tpl/raw.db
  else
    cp /tmp/tpl/download.bin /tmp/tpl/raw.db
  fi
else
  if [ -n "${ZEQI_TEMPLATE_RELEASE_VERSION}" ]; then
    TAG="v${ZEQI_TEMPLATE_RELEASE_VERSION#v}"
    BASE_URL="https://github.com/banbanzhige/zeqi/releases/download/${TAG}"
  else
    BASE_URL="https://github.com/banbanzhige/zeqi/releases/latest/download"
  fi
  echo "[docker-build] 拉取并校验官方更新清单（强制 Ed25519 验签）: ${BASE_URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 60 "${BASE_URL}/update-manifest.json" -o /tmp/tpl/manifest.json
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 60 "${BASE_URL}/update-manifest.json.sig" -o /tmp/tpl/manifest.json.sig
  java /workspace/scripts/SignUpdateManifest.java verify "${UPDATE_PUBLIC_KEY}" /tmp/tpl/manifest.json /tmp/tpl/manifest.json.sig

  read -r VER ASSET SIZE SHA < <(python3 -c 'import json; d=json.load(open("/tmp/tpl/manifest.json")); b=d["components"]["bundle"]; print(d["version"], b["asset"], b["size"], b["sha256"])')
  URL="https://github.com/banbanzhige/zeqi/releases/download/v${VER}/${ASSET}"
  echo "[docker-build] 下载并校验官方更新包: ${URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 "${URL}" -o /tmp/tpl/bundle.zip
  ACTUAL_SIZE="$(stat -c '%s' /tmp/tpl/bundle.zip)"
  if [ "${ACTUAL_SIZE}" != "${SIZE}" ]; then
    echo "[docker-build] 更新包大小不符: 期望 ${SIZE}，实际 ${ACTUAL_SIZE}" >&2
    exit 1
  fi
  echo "${SHA}  /tmp/tpl/bundle.zip" | sha256sum -c -
  unzip -p /tmp/tpl/bundle.zip app/template/zeqi.db > /tmp/tpl/raw.db
fi

test -s /tmp/tpl/raw.db
unzip -j /workspace/zeqi.jar 'BOOT-INF/lib/sqlite-jdbc-*.jar' 'BOOT-INF/lib/slf4j-api-*.jar' -d /tmp/tpl-cp >/dev/null
java -cp "/tmp/tpl-cp/*" /workspace/scripts/BuildCleanTemplateDb.java /tmp/tpl/raw.db /workspace/template/zeqi.db
test -s /workspace/template/zeqi.db
rm -rf /tmp/tpl /tmp/tpl-cp
EOF

# ==============================================================================
# Stage 3: Lightweight JRE 21 + CJK fonts runtime image
# ==============================================================================
FROM eclipse-temurin:21-jre-jammy AS runtime

LABEL org.opencontainers.image.title="ZeQi (择栖)" \
      org.opencontainers.image.description="择栖 ZeQi · AI 求职决策工作台（NAS / Linux 单卷 Docker 服务端）" \
      org.opencontainers.image.source="https://github.com/banbanzhige/zeqi"

ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    ZEQI_RUN_MODE=server \
    SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=9527 \
    ZEQI_AUTO_OPEN_UI=false \
    ZEQI_UI_APP_WINDOW=false \
    ZEQI_DATA_DIR=/data \
    ZEQI_DB_URL=jdbc:sqlite:/data/db/zeqi.db?busy_timeout=5000&journal_mode=WAL \
    ZEQI_DB_TEMPLATE=/app/template/zeqi.db \
    ZEQI_LOG_FILE=/data/logs/zeqi.log \
    ZEQI_UPDATE_ENABLED=false \
    ZEQI_UPDATER_PROTOCOL=0 \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

# 安装运行所需最小依赖：
# - fonts-noto-cjk + fontconfig: 保证 PDF / Markdown 渲染 Boss 图片简历时中文无方框乱码
# - curl: 容器 HEALTHCHECK 探针
# - gosu: 支持 NAS 场景 PUID/PGID 降权以非 root 运行
# - tzdata: 支持 TZ=Asia/Shanghai 时区
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        fontconfig \
        fonts-noto-cjk \
        gosu \
        tzdata \
    && fc-cache -fv \
    && rm -rf /var/lib/apt/lists/* \
    && (getent group 1000 >/dev/null || groupadd -g 1000 zeqi) \
    && (id -u 1000 >/dev/null 2>&1 || useradd -u 1000 -g 1000 -m -s /usr/sbin/nologin zeqi) \
    && mkdir -p /app/template /data \
    && chown -R 1000:1000 /app /data

WORKDIR /app

COPY --from=backend-builder --chown=1000:1000 /workspace/zeqi.jar /app/zeqi.jar
COPY --from=backend-builder --chown=1000:1000 /workspace/template/zeqi.db /app/template/zeqi.db
COPY --chown=1000:1000 LICENSE NOTICE THIRD_PARTY_NOTICES.md /app/
COPY --chmod=0755 docker/entrypoint.sh /app/entrypoint.sh

EXPOSE 9527
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD curl -fsS --max-time 3 "http://127.0.0.1:${SERVER_PORT:-9527}/api/health" \
        | grep -Eq '"status"[[:space:]]*:[[:space:]]*"(UP|DEGRADED|HEALTHY)"' || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
