# 择栖（ZeQi）NAS / Linux 单卷 Docker 化多阶段构建镜像
# 阶段 1 (frontend-builder): Node 20 + 固定版本 pnpm 构建 Next.js 静态前端产物
# 阶段 2 (template-fetcher): 独立缓存层拉取官方 Release 模板库并强制 Ed25519 + 大小 + SHA-256 验签
# 阶段 3 (backend-builder):  JDK 21 打包 Spring Boot bootJar 并经 BuildCleanTemplateDb 二次脱敏断言
# 阶段 4 (runtime):          轻量 JRE 21 + 中文字体（fonts-noto-cjk / fonts-wqy-zenhei）运行时镜像，单卷持久化至 /data

# ==============================================================================
# Stage 1: Frontend static build (Next.js export -> src/main/resources/dist)
# ==============================================================================
FROM node:20-bookworm-slim AS frontend-builder

ARG PNPM_VERSION=12.29.0

WORKDIR /workspace/front

RUN corepack enable \
    && corepack prepare "pnpm@${PNPM_VERSION}" --activate

COPY front/package.json front/pnpm-lock.yaml front/pnpm-workspace.yaml ./
# pnpm 可能因忽略 sharp/unrs-resolver 构建脚本返回非零退出码，安装后显式校验 next 是否就绪
RUN (pnpm install --frozen-lockfile || true) \
    && test -d node_modules/next

COPY front/ ./
RUN node node_modules/next/dist/bin/next build \
    && node scripts/copy-dist.mjs \
    && test -f /workspace/src/main/resources/dist/index.html

# ==============================================================================
# Stage 2: Verified official template DB fetch (cached independently of src/)
# ==============================================================================
FROM eclipse-temurin:21-jdk-jammy AS template-fetcher

# 国内构建加速镜像前缀（对齐后端 ZEQI_UPDATE_MIRROR_PREFIX，例如 https://ghproxy.net/），
# 走镜像拉取时仍完整保留官方 Ed25519 验签 + 文件大小 + SHA-256 校验（推荐）。
ARG ZEQI_RELEASE_MIRROR_PREFIX=""
# 指定拉取特定已签发版本的官方模板库（语义化版本号，如 1.2.0），留空则拉取 latest。
ARG ZEQI_TEMPLATE_RELEASE_VERSION=""
# 高级自定义直连模板库地址（支持 .zip 更新包或 .db 文件）。
# 注意：使用 ZEQI_TEMPLATE_URL 会跳过官方 Ed25519 签名校验（BuildCleanTemplateDb 仅清空非字典表数据，
# 不会清理恶意 trigger/view 或校验字典表内容），建议优先使用 ZEQI_RELEASE_MIRROR_PREFIX 或配合下方 SHA-256 校验。
ARG ZEQI_TEMPLATE_URL=""
ARG ZEQI_TEMPLATE_SHA256=""

WORKDIR /tmp/tpl

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl unzip python3 ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY scripts/SignUpdateManifest.java /tmp/tpl/SignUpdateManifest.java

RUN bash -euo pipefail <<'EOF'
# 生产公钥同步自 src/main/java/com/zeqi/application/update/UpdateTrustAnchor.java (PRODUCTION_PUBLIC_KEY_HEX)
UPDATE_PUBLIC_KEY="94b5b312f441ff6cb719f09f798e38d416987d7d10690f15aae14a391156d56a"

apply_mirror() {
  local raw_url="$1"
  if [ -n "${ZEQI_RELEASE_MIRROR_PREFIX}" ]; then
    printf '%s/%s\n' "${ZEQI_RELEASE_MIRROR_PREFIX%/}" "${raw_url}"
  else
    printf '%s\n' "${raw_url}"
  fi
}

validate_semver() {
  local val="$1"
  case "$val" in
    ""|*..*|*/*|*\\*)
      echo "[docker-build] 非法语义化版本号: ${val}" >&2
      exit 1
      ;;
  esac
  if ! printf '%s\n' "$val" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$'; then
    echo "[docker-build] 版本号格式不合法（仅允许标准 semver）: ${val}" >&2
    exit 1
  fi
}

if [ -n "${ZEQI_TEMPLATE_URL}" ]; then
  echo "[docker-build] 警告：使用自定义 ZEQI_TEMPLATE_URL 将跳过官方 Ed25519 签名校验: ${ZEQI_TEMPLATE_URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --speed-limit 10240 --speed-time 60 --max-time 900 "${ZEQI_TEMPLATE_URL}" -o /tmp/tpl/download.bin
  if [ -n "${ZEQI_TEMPLATE_SHA256}" ]; then
    echo "${ZEQI_TEMPLATE_SHA256}  /tmp/tpl/download.bin" | sha256sum -c -
  fi
  if unzip -tq /tmp/tpl/download.bin >/dev/null 2>&1; then
    unzip -p /tmp/tpl/download.bin app/template/zeqi.db > /tmp/tpl/raw.db
  else
    cp /tmp/tpl/download.bin /tmp/tpl/raw.db
  fi
else
  REQ_VER=""
  if [ -n "${ZEQI_TEMPLATE_RELEASE_VERSION}" ]; then
    REQ_VER="${ZEQI_TEMPLATE_RELEASE_VERSION#v}"
    validate_semver "${REQ_VER}"
    RAW_BASE_URL="https://github.com/banbanzhige/zeqi/releases/download/v${REQ_VER}"
  else
    RAW_BASE_URL="https://github.com/banbanzhige/zeqi/releases/latest/download"
  fi

  MANIFEST_URL="$(apply_mirror "${RAW_BASE_URL}/update-manifest.json")"
  SIG_URL="$(apply_mirror "${RAW_BASE_URL}/update-manifest.json.sig")"

  echo "[docker-build] 拉取并校验官方更新清单（强制 Ed25519 验签）: ${MANIFEST_URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 60 "${MANIFEST_URL}" -o /tmp/tpl/manifest.json
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 60 "${SIG_URL}" -o /tmp/tpl/manifest.json.sig
  java /tmp/tpl/SignUpdateManifest.java verify "${UPDATE_PUBLIC_KEY}" /tmp/tpl/manifest.json /tmp/tpl/manifest.json.sig

  read -r VER ASSET SIZE SHA < <(python3 -c 'import json; d=json.load(open("/tmp/tpl/manifest.json")); b=d["components"]["bundle"]; print(d["version"], b["asset"], b["size"], b["sha256"])')
  VER_CLEAN="${VER#v}"
  validate_semver "${VER_CLEAN}"

  if [ -n "${REQ_VER}" ] && [ "${VER_CLEAN}" != "${REQ_VER}" ]; then
    echo "[docker-build] 清单版本与请求的 ZEQI_TEMPLATE_RELEASE_VERSION 不符: 期望 ${REQ_VER}，实际 ${VER_CLEAN}" >&2
    exit 1
  fi
  EXPECTED_ASSET="zeqi-update-v${VER_CLEAN}.zip"
  if [ "${ASSET}" != "${EXPECTED_ASSET}" ]; then
    echo "[docker-build] 清单更新包文件名异常: 期望 ${EXPECTED_ASSET}，实际 ${ASSET}" >&2
    exit 1
  fi

  BUNDLE_URL="$(apply_mirror "https://github.com/banbanzhige/zeqi/releases/download/v${VER_CLEAN}/${ASSET}")"
  echo "[docker-build] 下载并校验官方更新包: ${BUNDLE_URL}"
  curl -fsSL --retry 3 --connect-timeout 15 --speed-limit 10240 --speed-time 60 --max-time 900 "${BUNDLE_URL}" -o /tmp/tpl/bundle.zip

  ACTUAL_SIZE="$(stat -c '%s' /tmp/tpl/bundle.zip)"
  if [ "${ACTUAL_SIZE}" != "${SIZE}" ]; then
    echo "[docker-build] 更新包大小不符: 期望 ${SIZE}，实际 ${ACTUAL_SIZE}" >&2
    exit 1
  fi
  echo "${SHA}  /tmp/tpl/bundle.zip" | sha256sum -c -
  unzip -p /tmp/tpl/bundle.zip app/template/zeqi.db > /tmp/tpl/raw.db
fi

test -s /tmp/tpl/raw.db
rm -f /tmp/tpl/bundle.zip /tmp/tpl/download.bin /tmp/tpl/manifest.json /tmp/tpl/manifest.json.sig
EOF

# ==============================================================================
# Stage 3: Backend bootJar build + BuildCleanTemplateDb sanitization
# ==============================================================================
FROM eclipse-temurin:21-jdk-jammy AS backend-builder

WORKDIR /workspace

RUN apt-get update \
    && apt-get install -y --no-install-recommends unzip \
    && rm -rf /var/lib/apt/lists/*

# 先拷贝 Gradle 包装器与构建脚本，最大化依赖层缓存命中率
COPY gradlew gradle.properties settings.gradle build.gradle.kts ./
COPY gradle/ ./gradle/
RUN chmod +x ./gradlew \
    && ./gradlew dependencies --no-daemon || true

# 拷贝源码、模板脱敏脚本与前端静态产物
COPY src/ ./src/
COPY scripts/BuildCleanTemplateDb.java ./scripts/BuildCleanTemplateDb.java
COPY --from=frontend-builder /workspace/src/main/resources/dist ./src/main/resources/dist
COPY --from=template-fetcher /tmp/tpl/raw.db /tmp/tpl/raw.db

# 打包 Spring Boot 可执行 JAR，并对模板库执行 BuildCleanTemplateDb 二次脱敏与零行断言
RUN ./gradlew bootJar -x buildFrontend -x test --no-daemon \
    && cp "$(ls -1 build/libs/zeqi-*.jar | grep -v -- '-plain\.jar$' | head -n 1)" /workspace/zeqi.jar \
    && mkdir -p /tmp/tpl-cp /workspace/template \
    && unzip -j /workspace/zeqi.jar 'BOOT-INF/lib/sqlite-jdbc-*.jar' 'BOOT-INF/lib/slf4j-api-*.jar' -d /tmp/tpl-cp >/dev/null \
    && java -cp "/tmp/tpl-cp/*" /workspace/scripts/BuildCleanTemplateDb.java /tmp/tpl/raw.db /workspace/template/zeqi.db \
    && test -s /workspace/template/zeqi.db \
    && rm -rf /tmp/tpl /tmp/tpl-cp

# ==============================================================================
# Stage 4: Lightweight JRE 21 + CJK fonts runtime image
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
# - fonts-noto-cjk + fonts-wqy-zenhei + fontconfig:
#   fonts-noto-cjk 供 Java2D Markdown 简历渲染使用（Noto Sans CJK SC）；
#   fonts-wqy-zenhei 提供 TrueType 中文字体供 PDFBox 渲染未嵌入中文字体的 PDF 简历兜底，避免方框乱码
# - curl: 容器 HEALTHCHECK 探针
# - gosu: 支持 NAS 场景 PUID/PGID 降权以非 root 运行
# - tzdata: 支持 TZ=Asia/Shanghai 时区
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        fontconfig \
        fonts-noto-cjk \
        fonts-wqy-zenhei \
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
COPY --from=backend-builder --chown=1000:1000 --chmod=0444 /workspace/template/zeqi.db /app/template/zeqi.db
COPY --chown=1000:1000 LICENSE NOTICE THIRD_PARTY_NOTICES.md /app/
COPY --chmod=0755 docker/entrypoint.sh /app/entrypoint.sh

EXPOSE 9527
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD curl -fsS --max-time 3 "http://127.0.0.1:${SERVER_PORT:-9527}/api/health" \
        | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
