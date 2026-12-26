# 择栖（ZeQi）官方唯一全功能 NAS / Linux 单卷 Docker 镜像
# 阶段 1 (frontend-builder):        Node 20 + 固定版本 pnpm 构建 Next.js 静态前端产物
# 阶段 2 (template-fetcher):        独立缓存层拉取官方 Release 模板库并强制 Ed25519 + 大小 + SHA-256 验签
# 阶段 3 (browser-runtime-builder): 独立缓存层装配固定版本 Node + patchright-core + 同主版本开源 Chromium（BSD-3-Clause）
# 阶段 4 (backend-builder):         JDK 21 打包 Spring Boot bootJar 并经 BuildCleanTemplateDb 二次脱敏断言
# 阶段 5 (runtime):                 JRE 21 + 中文字体（fonts-noto-cjk / fonts-wqy-zenhei）+ Xvfb/noVNC + tini PID 1，单卷持久化至 /data

# ==============================================================================
# Stage 1: Frontend static build (Next.js export -> src/main/resources/dist)
# ==============================================================================
FROM node:20-bookworm-slim AS frontend-builder

ARG PNPM_VERSION=12.29.0
ARG NPM_REGISTRY=""

WORKDIR /workspace/front

RUN if [ -n "${NPM_REGISTRY}" ]; then \
      export COREPACK_NPM_REGISTRY="${NPM_REGISTRY}"; \
    fi \
    && corepack enable \
    && corepack prepare "pnpm@${PNPM_VERSION}" --activate

COPY front/package.json front/pnpm-lock.yaml front/pnpm-workspace.yaml ./
# pnpm 可能因忽略 sharp/unrs-resolver 构建脚本返回非零退出码，安装后显式校验 next 是否就绪
RUN if [ -n "${NPM_REGISTRY}" ]; then \
      export npm_config_registry="${NPM_REGISTRY}"; \
    fi \
    && (pnpm install --frozen-lockfile || true) \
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
# 指定拉取特定已签发版本的官方模板库（语义化版本号，如 1.2.5），留空则拉取 latest。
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
# Stage 3: Bundled open-source browser runtime (Node + patchright-core + Chromium)
# 独立缓存层：改动 Java/前端业务代码时不重复下载开源 Chromium 与 Patchright 驱动
# ==============================================================================
FROM eclipse-temurin:21-jre-jammy AS browser-runtime-builder

ARG TARGETARCH
# 固定 Node.js LTS 版本（SHA-256 校验，与 Ubuntu Jammy glibc 2.35 完全兼容）
ARG NODE_VERSION=20.20.2
# 与 build.gradle.kts 中 val patchrightVersion 保持严格一致
ARG PATCHRIGHT_VERSION=1.62.1
# 与 patchright-core browsers.json 同主版本（151.x）的开源 Chromium 便携构建（BSD-3-Clause，绝不分发专有 Google Chrome）
ARG CHROMIUM_RELEASE_TAG=151.0.7922.173-1
ARG CHROMIUM_SHA256_AMD64=e8149d382cf378456536371a4998cb8e6a0c3a2fcd12c05ed022e42d9e9f8f34
ARG CHROMIUM_SHA256_ARM64=aaff0e10fef7628b0e5cb09049312b6c811ca7e741e96c8c196d9b8dc3c992f1
# 可选国内镜像参数（保留全部 SHA-256 校验）
ARG ZEQI_RELEASE_MIRROR_PREFIX=""
ARG NODE_DIST_MIRROR="https://nodejs.org/dist"
ARG NPM_REGISTRY=""

WORKDIR /tmp/browser-build

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates xz-utils python3 \
    && rm -rf /var/lib/apt/lists/*

RUN bash -euo pipefail <<'EOF'
ARCH="${TARGETARCH:-$(dpkg --print-architecture)}"
case "${ARCH}" in
  amd64)
    NODE_ARCH="x64"
    CHROME_ARCH="x86_64"
    CHROME_SHA="${CHROMIUM_SHA256_AMD64}"
    ;;
  arm64)
    NODE_ARCH="arm64"
    CHROME_ARCH="arm64"
    CHROME_SHA="${CHROMIUM_SHA256_ARM64}"
    ;;
  *) echo "[docker-build] 不支持的架构: ${ARCH}" >&2; exit 1 ;;
esac

apply_mirror() {
  local raw_url="$1"
  if [ -n "${ZEQI_RELEASE_MIRROR_PREFIX}" ]; then
    printf '%s/%s\n' "${ZEQI_RELEASE_MIRROR_PREFIX%/}" "${raw_url}"
  else
    printf '%s\n' "${raw_url}"
  fi
}

mkdir -p /opt/runtime/node /opt/runtime/patchright-driver /opt/runtime/chrome

# 1. 下载并 SHA-256 校验固定版本 Node.js
NODE_TAR="node-v${NODE_VERSION}-linux-${NODE_ARCH}.tar.xz"
NODE_BASE="${NODE_DIST_MIRROR%/}/v${NODE_VERSION}"
echo "[docker-build] 下载并校验 Node.js v${NODE_VERSION} (${NODE_ARCH})"
curl -fsSL --retry 3 --connect-timeout 15 --max-time 60 "${NODE_BASE}/SHASUMS256.txt" -o /tmp/browser-build/SHASUMS256.txt
curl -fsSL --retry 3 --connect-timeout 15 --speed-limit 10240 --speed-time 60 --max-time 600 "${NODE_BASE}/${NODE_TAR}" -o "/tmp/browser-build/${NODE_TAR}"
grep " ${NODE_TAR}\$" /tmp/browser-build/SHASUMS256.txt | (cd /tmp/browser-build && sha256sum -c -)
tar -xJf "/tmp/browser-build/${NODE_TAR}" -C /opt/runtime/node --strip-components=1
rm -f "/tmp/browser-build/${NODE_TAR}" /tmp/browser-build/SHASUMS256.txt
export PATH="/opt/runtime/node/bin:${PATH}"

# 2. 安装与 build.gradle.kts 同步版本的 patchright-core 并装配为 <driverDir>/package/cli.js
echo "[docker-build] 装配 patchright-core@${PATCHRIGHT_VERSION}"
NPM_ARGS=(install "patchright-core@${PATCHRIGHT_VERSION}" --prefix /tmp/pr-stage --no-audit --no-fund --loglevel=error)
if [ -n "${NPM_REGISTRY}" ]; then
  NPM_ARGS+=(--registry="${NPM_REGISTRY}")
fi
npm "${NPM_ARGS[@]}"
test -f /tmp/pr-stage/node_modules/patchright-core/cli.js
cp -a /tmp/pr-stage/node_modules/patchright-core /opt/runtime/patchright-driver/package
printf '%s\n' "${PATCHRIGHT_VERSION}" > /opt/runtime/patchright-driver/.version
rm -rf /tmp/pr-stage

# 3. 下载并 SHA-256 校验与 patchright-core browsers.json 同主版本的 Linux 开源 Chromium（BSD-3-Clause）
REQUIRED_MAJOR="$(python3 -c 'import json; d=json.load(open("/opt/runtime/patchright-driver/package/browsers.json")); b=[x for x in d["browsers"] if x["name"]=="chromium"][0]; print(str(b["browserVersion"]).split(".")[0])')"
if [[ "${CHROMIUM_RELEASE_TAG}" != "${REQUIRED_MAJOR}."* ]]; then
  echo "[docker-build] CHROMIUM_RELEASE_TAG (${CHROMIUM_RELEASE_TAG}) 与 Patchright 要求主版本 (${REQUIRED_MAJOR}) 不一致" >&2
  exit 1
fi
CHROME_TAR="ungoogled-chromium-${CHROMIUM_RELEASE_TAG}-${CHROME_ARCH}_linux.tar.xz"
CHROME_URL="$(apply_mirror "https://github.com/ungoogled-software/ungoogled-chromium-portablelinux/releases/download/${CHROMIUM_RELEASE_TAG}/${CHROME_TAR}")"
echo "[docker-build] 下载并校验开源 Chromium ${CHROMIUM_RELEASE_TAG} (${CHROME_ARCH}): ${CHROME_URL}"
curl -fsSL --retry 3 --connect-timeout 15 --speed-limit 10240 --speed-time 60 --max-time 900 "${CHROME_URL}" -o "/tmp/browser-build/${CHROME_TAR}"
echo "${CHROME_SHA}  /tmp/browser-build/${CHROME_TAR}" | sha256sum -c -
tar -xJf "/tmp/browser-build/${CHROME_TAR}" -C /opt/runtime/chrome --strip-components=1
rm -f "/tmp/browser-build/${CHROME_TAR}"
test -x /opt/runtime/chrome/chrome

# 瘦身 /opt/runtime/node：运行时仅需 bin/node（移除 npm/corepack/headers 节省 ~60MB）
mkdir -p /tmp/node-min/bin
cp -a /opt/runtime/node/bin/node /tmp/node-min/bin/node
cp -a /opt/runtime/node/LICENSE /tmp/node-min/LICENSE
rm -rf /opt/runtime/node
mv /tmp/node-min /opt/runtime/node
EOF

# ==============================================================================
# Stage 4: Backend bootJar build + BuildCleanTemplateDb sanitization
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
# Stage 5: Lightweight JRE 21 + CJK fonts + Xvfb/noVNC + bundled Chromium runtime
# ==============================================================================
FROM eclipse-temurin:21-jre-jammy AS runtime

LABEL org.opencontainers.image.title="ZeQi (择栖)" \
      org.opencontainers.image.description="择栖 ZeQi · AI 求职决策工作台（官方全功能 NAS / Linux 单卷 Docker 镜像）" \
      org.opencontainers.image.source="https://github.com/banbanzhige/zeqi"

ENV TZ=Asia/Shanghai \
    LANG=zh_CN.UTF-8 \
    LC_ALL=zh_CN.UTF-8 \
    LANGUAGE=zh_CN:zh \
    ZEQI_RUN_MODE=server \
    SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=9527 \
    ZEQI_AUTO_OPEN_UI=false \
    ZEQI_UI_APP_WINDOW=false \
    ZEQI_DATA_DIR=/data \
    ZEQI_RUNTIME_DIR=/app/runtime \
    PLAYWRIGHT_NODEJS_PATH=/app/runtime/node/bin/node \
    ZEQI_DB_URL=jdbc:sqlite:/data/db/zeqi.db?busy_timeout=5000&journal_mode=WAL \
    ZEQI_DB_TEMPLATE=/app/template/zeqi.db \
    ZEQI_LOG_FILE=/data/logs/zeqi.log \
    ZEQI_UPDATE_ENABLED=false \
    ZEQI_UPDATER_PROTOCOL=0 \
    DISPLAY=:99 \
    ZEQI_SCREEN_RESOLUTION=1366x860x24 \
    ZEQI_REMOTE_BROWSER_ENABLED=true \
    ZEQI_BROWSER_NO_SANDBOX=false \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=45.0"

# 安装运行所需最小依赖：
# - tini: 容器 PID 1，负责回收 Chromium/Xvfb/x11vnc 僵尸子进程并透传停机信号
# - fonts-noto-cjk + fonts-wqy-zenhei + fontconfig: Markdown 与 PDF 中文简历渲染无方框乱码
# - xvfb + x11vnc + novnc + websockify + openbox: 容器内虚拟图形显示与单端口认证远程扫码画布（仅监听 127.0.0.1）
# - libnss3 等最小 Chromium 共享库
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        fontconfig \
        fonts-noto-cjk \
        fonts-wqy-zenhei \
        gosu \
        locales \
        tini \
        tzdata \
        xvfb \
        x11vnc \
        novnc \
        websockify \
        openbox \
        xauth \
        libasound2 \
        libatk-bridge2.0-0 \
        libatk1.0-0 \
        libatspi2.0-0 \
        libcairo2 \
        libcups2 \
        libdbus-1-3 \
        libdrm2 \
        libexpat1 \
        libgbm1 \
        libglib2.0-0 \
        libnspr4 \
        libnss3 \
        libpango-1.0-0 \
        libwayland-client0 \
        libx11-6 \
        libx11-xcb1 \
        libxcb1 \
        libxcomposite1 \
        libxdamage1 \
        libxext6 \
        libxfixes3 \
        libxkbcommon0 \
        libxrandr2 \
        libxshmfence1 \
        libxss1 \
        libxtst6 \
    && sed -i 's/^# *zh_CN\.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen \
    && locale-gen zh_CN.UTF-8 \
    && fc-cache -fv \
    && rm -rf /var/lib/apt/lists/* \
    && (getent group 1000 >/dev/null || groupadd -g 1000 zeqi) \
    && (id -u 1000 >/dev/null 2>&1 || useradd -u 1000 -g 1000 -m -s /usr/sbin/nologin zeqi) \
    && mkdir -p /app/template /app/runtime /data /etc/xdg/openbox \
    && chown -R 1000:1000 /app /data

# 极简 openbox 规则：让容器内抓岗浏览器窗口自动最大化铺满 Xvfb 画布，便于桌面与手机触屏扫码
RUN cat <<'EOF' > /etc/xdg/openbox/rc.xml
<?xml version="1.0" encoding="UTF-8"?>
<openbox_config xmlns="http://openbox.org/3.4/rc">
  <applications>
    <application class="*">
      <decor>no</decor>
      <maximized>yes</maximized>
    </application>
  </applications>
</openbox_config>
EOF

WORKDIR /app

COPY --from=backend-builder --chown=1000:1000 /workspace/zeqi.jar /app/zeqi.jar
COPY --from=backend-builder --chown=1000:1000 --chmod=0444 /workspace/template/zeqi.db /app/template/zeqi.db
COPY --from=browser-runtime-builder --chown=1000:1000 /opt/runtime /app/runtime
COPY --chown=1000:1000 --chmod=0644 docker/CHROMIUM-LICENSE /tmp/chromium-license
COPY --chown=1000:1000 LICENSE NOTICE THIRD_PARTY_NOTICES.md /app/
COPY --chmod=0755 docker/entrypoint.sh /app/entrypoint.sh

# 构建期合规门禁（延续 scripts/package-desktop.ps1 约束）：
# 校验内置浏览器为开源 Chromium、主版本与 patchright-core browsers.json 一致，且必须随附 BSD-3-Clause LICENSE（绝不分发专有 Google Chrome）
RUN bash -euo pipefail <<'EOF'
if [ ! -f /app/runtime/chrome/LICENSE ]; then
  install -m 0644 -o 1000 -g 1000 /tmp/chromium-license /app/runtime/chrome/LICENSE
fi
rm -f /tmp/chromium-license

REQUIRED_MAJOR="$(/app/runtime/node/bin/node -e 'const b=require("/app/runtime/patchright-driver/package/browsers.json").browsers.find(x=>x.name==="chromium"); console.log(String(b.browserVersion).split(".")[0])')"
VER_OUT="$(/app/runtime/chrome/chrome --version)"
echo "[docker-build] 内置浏览器版本校验: ${VER_OUT} (期望主版本 ${REQUIRED_MAJOR})"
if ! printf '%s\n' "${VER_OUT}" | grep -Eq "^Chromium ${REQUIRED_MAJOR}\."; then
  echo "[docker-build] 合规门禁失败：必须为开源 Chromium ${REQUIRED_MAJOR}.x，实际: ${VER_OUT}" >&2
  exit 1
fi
if printf '%s\n' "${VER_OUT}" | grep -Eiq "Google Chrome"; then
  echo "[docker-build] 合规门禁失败：禁止分发专有 Google Chrome" >&2
  exit 1
fi
if [ ! -s /app/runtime/chrome/LICENSE ]; then
  echo "[docker-build] 合规门禁失败：镜像缺少 /app/runtime/chrome/LICENSE" >&2
  exit 1
fi
grep -qi "Chromium Authors" /app/runtime/chrome/LICENSE
grep -qi "Redistribution and use in source and binary forms" /app/runtime/chrome/LICENSE
grep -qi "THIS SOFTWARE IS PROVIDED" /app/runtime/chrome/LICENSE
echo "[docker-build] 开源 Chromium BSD-3-Clause LICENSE 校验通过"
EOF

# 严禁暴露 5900/6080 等 VNC/noVNC 端口：容器外唯一入口为 9527 认证端口
EXPOSE 9527
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD curl -fsS --max-time 3 "http://127.0.0.1:${SERVER_PORT:-9527}/api/health" \
        | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' || exit 1

ENTRYPOINT ["/usr/bin/tini", "--", "/app/entrypoint.sh"]
