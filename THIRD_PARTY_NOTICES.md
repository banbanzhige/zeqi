# 第三方开源组件与运行时许可声明（Third-Party Notices）

**择栖（ZeQi）** 在源码构建、桌面分发包及官方 Docker 镜像中使用或内嵌了以下第三方开源软件与运行时组件。各第三方组件均归其各自版权方所有，并继续遵循其原有开源许可协议（不因择栖主仓库采用 PolyForm Noncommercial 1.0.0 而改变其原有许可条款）。

---

## 一、桌面便携包与官方 Docker 镜像内嵌运行时组件

| 组件 | 用途 | 许可协议 | 许可文本位置 / 参考 |
| :--- | :--- | :--- | :--- |
| **OpenJDK 21 (jlink JRE)** | 本地后端运行环境 | GPL-2.0 with Classpath Exception | 随便携包完整保留于 `runtime/jre/legal/` 目录 |
| **Node.js** | 浏览器驱动进程运行时 | MIT | <https://github.com/nodejs/node/blob/main/LICENSE> |
| **Patchright Core** | 浏览器自动化驱动 | Apache-2.0 | <https://github.com/Kaliiiiiiiiii-Vinyzu/patchright-nodejs> |
| **Chromium** | 全内置便携版与官方 Docker 镜像内置开源浏览器 | BSD-3-Clause（Chromium 本体） | `runtime/chrome/LICENSE` · [Chromium 源码](https://github.com/chromium/chromium) · [Windows 便携构建](https://github.com/ungoogled-software/ungoogled-chromium-windows) · [Linux 便携构建](https://github.com/ungoogled-software/ungoogled-chromium-portablelinux) |
| **Tauri 2** | Windows 轻量桌面壳与系统托盘 | MIT / Apache-2.0 | <https://github.com/tauri-apps/tauri> |

Windows 与 Linux 便携构建分别来自 ungoogled-chromium Windows 与 ungoogled-chromium-portablelinux 项目，许可声明保留于 `runtime/chrome/LICENSE`。Chromium 随附的第三方组件继续适用各自许可，浏览器中的 `chrome://credits` 列出相关声明。Chromium 及相关组件的版权方、贡献者和商标持有人未对择栖提供背书。

### 官方 Docker 镜像附加运行时组件

官方 Docker 镜像基于 Ubuntu Jammy（`eclipse-temurin:21-jre-jammy`）额外安装或向浏览器前端分发以下开源组件（完整版权文本随发行版包保留于容器内 `/usr/share/doc/*/copyright`）：

| 组件 | 用途 | 许可协议 | 项目主页 |
| :--- | :--- | :--- | :--- |
| **noVNC** | 单端口认证远程扫码画布前端页面 | MPL-2.0 | <https://github.com/novnc/noVNC> |
| **websockify** | 容器内回环 WebSocket ↔ RFB 代理 | LGPL-3.0 | <https://github.com/novnc/websockify> |
| **x11vnc** | 容器内回环 Xvfb 屏幕共享服务端 | GPL-2.0 | <https://github.com/LibVNC/x11vnc> |
| **Openbox** | 容器内极简窗口管理器 | GPL-2.0 | <http://openbox.org/> |
| **Xvfb (X.Org)** | 容器内虚拟图形显示服务 | MIT | <https://www.x.org/> |
| **tini** | 容器 PID 1 信号转发与子进程回收 | MIT | <https://github.com/krallin/tini> |
| **gosu** | 容器 PUID/PGID 降权执行工具 | Apache-2.0 | <https://github.com/tianon/gosu> |
| **Noto CJK / 文泉驿正黑字体** | Markdown 与 PDF 中文简历渲染字体 | OFL-1.1 / GPL-2.0 with font exception | <https://github.com/notofonts/noto-cjk> |

---

## 二、主要后端依赖（Java / Gradle）

| 组件 | 许可协议 | 项目主页 |
| :--- | :--- | :--- |
| Spring Boot / Spring Framework | Apache-2.0 | <https://spring.io/projects/spring-boot> |
| MyBatis-Plus | Apache-2.0 | <https://github.com/baomidou/mybatis-plus> |
| sqlite-jdbc (xerial) | Apache-2.0 | <https://github.com/xerial/sqlite-jdbc> |
| Playwright for Java | Apache-2.0 | <https://github.com/microsoft/playwright-java> |
| Apache PDFBox | Apache-2.0 | <https://pdfbox.apache.org/> |
| Apache HttpComponents Client 5 | Apache-2.0 | <https://hc.apache.org/> |
| Apache FreeMarker | Apache-2.0 | <https://freemarker.apache.org/> |
| Jackson | Apache-2.0 | <https://github.com/FasterXML/jackson> |
| dotenv-java | Apache-2.0 | <https://github.com/cdimascio/dotenv-java> |
| Jakarta Annotations API | EPL-2.0 / GPL-2.0-with-classpath-exception | <https://projects.eclipse.org/projects/ee4j.ca> |
| JSON-Java (`org.json`) | The JSON License | <https://github.com/stleary/JSON-java> |
| Project Lombok（仅编译期） | MIT | <https://projectlombok.org/> |

---

## 三、主要前端与桌面壳依赖（TypeScript / Rust）

| 组件 | 许可协议 | 项目主页 |
| :--- | :--- | :--- |
| Next.js | MIT | <https://github.com/vercel/next.js> |
| React / React DOM | MIT | <https://github.com/facebook/react> |
| Tailwind CSS / tailwindcss-animate | MIT | <https://tailwindcss.com/> |
| Radix UI (`react-label`, `react-slot`, `react-tabs`) | MIT | <https://www.radix-ui.com/> |
| Chart.js | MIT | <https://www.chartjs.org/> |
| Leaflet | BSD-2-Clause | <https://leafletjs.com/> |
| Lucide Icons (`lucide-react`) | ISC | <https://lucide.dev/> |
| React Icons (`react-icons`) | MIT | <https://github.com/react-icons/react-icons> |
| Framer Motion | MIT | <https://github.com/motiondivision/motion> |
| sql.js | MIT | <https://github.com/sql-js/sql.js> |
| next-themes / clsx / tailwind-merge / class-variance-authority | MIT / Apache-2.0 | 对应 npm 包元数据 |
| Serde / serde_json / windows-sys（Rust） | MIT / Apache-2.0 | <https://crates.io/> |

---

如对本声明中任何第三方组件的归属或合规信息有疑问，请在项目仓库提交 Issue 告知，我们将第一时间核实补充。
