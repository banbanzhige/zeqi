package com.zeqi.application.controller;

import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.nio.charset.StandardCharsets;

/**
 * [T-52] 择栖受控求职浏览器常驻最左侧本地提醒页（仅限本机回环访问，零 JS、零敏感数据）。
 * // [PIT-08] Boss 直聘与智联招聘服务端实施 PC 网页端账号级单会话互踢，不可拆分到另一电脑浏览器独立登录（2026-12-21 真机实证）
 * <p>
 * 架构红线：
 * <ul>
 *     <li>严禁向 Boss / 智联 / 猎聘等第三方招聘网站 DOM 注入横幅或改写标题，也严禁开启 {@code enable-automation}；</li>
 *     <li>改为在受控浏览器最左侧保留本机提醒标签页，配合 Chromium 原生宋瓷天青外框与 Profile 徽标实现零侵入区分。</li>
 * </ul>
 */
@Controller
public class ControlledBrowserGuideController {

    public static final String GUIDE_PATH = "/controlled-browser-guide";
    public static final String GUIDE_TITLE = "择栖专用求职窗口 · 勿在另一电脑浏览器重复登录";

    private static final MediaType HTML_UTF8 = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);

    private static final String GUIDE_HTML = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <meta name="color-scheme" content="light dark">
              <title>择栖专用求职窗口 · 勿在另一电脑浏览器重复登录</title>
              <link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'%3E%3Crect width='64' height='64' rx='16' fill='%231a737a'/%3E%3Cpath d='M18 20h28v6H34v6h10v6H34v10h-7V26h-9z' fill='%23f4faf9'/%3E%3C/svg%3E">
              <style>
                :root {
                  --bg-light: #f3f7f7;
                  --bg-dark: #10161c;
                  --surface-light: #ffffff;
                  --surface-dark: #172028;
                  --surface-soft-light: #eaf3f3;
                  --surface-soft-dark: #1d2b33;
                  --border-light: #cfe0e1;
                  --border-dark: #2a3d47;
                  --text-light: #18262b;
                  --text-dark: #e6f0f1;
                  --muted-light: #4f666c;
                  --muted-dark: #9db2b8;
                  --accent-light: #1a737a;
                  --accent-dark: #63c5cc;
                  --warn-bg-light: #fdf6ec;
                  --warn-bg-dark: #2a2216;
                  --warn-border-light: #e9cfa8;
                  --warn-border-dark: #5c4625;
                  --warn-text-light: #7a4b12;
                  --warn-text-dark: #f2c98a;

                  --bg: var(--bg-light);
                  --surface: var(--surface-light);
                  --surface-soft: var(--surface-soft-light);
                  --border: var(--border-light);
                  --text: var(--text-light);
                  --muted: var(--muted-light);
                  --accent: var(--accent-light);
                  --warn-bg: var(--warn-bg-light);
                  --warn-border: var(--warn-border-light);
                  --warn-text: var(--warn-text-light);

                  color-scheme: light dark;
                }

                @media (prefers-color-scheme: dark) {
                  :root {
                    --bg: var(--bg-dark);
                    --surface: var(--surface-dark);
                    --surface-soft: var(--surface-soft-dark);
                    --border: var(--border-dark);
                    --text: var(--text-dark);
                    --muted: var(--muted-dark);
                    --accent: var(--accent-dark);
                    --warn-bg: var(--warn-bg-dark);
                    --warn-border: var(--warn-border-dark);
                    --warn-text: var(--warn-text-dark);
                  }
                }

                @supports (color: light-dark(white, black)) {
                  :root {
                    --bg: light-dark(var(--bg-light), var(--bg-dark));
                    --surface: light-dark(var(--surface-light), var(--surface-dark));
                    --surface-soft: light-dark(var(--surface-soft-light), var(--surface-soft-dark));
                    --border: light-dark(var(--border-light), var(--border-dark));
                    --text: light-dark(var(--text-light), var(--text-dark));
                    --muted: light-dark(var(--muted-light), var(--muted-dark));
                    --accent: light-dark(var(--accent-light), var(--accent-dark));
                    --warn-bg: light-dark(var(--warn-bg-light), var(--warn-bg-dark));
                    --warn-border: light-dark(var(--warn-border-light), var(--warn-border-dark));
                    --warn-text: light-dark(var(--warn-text-light), var(--warn-text-dark));
                  }
                }

                * { box-sizing: border-box; }

                body {
                  margin: 0;
                  min-height: 100vh;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  padding: 32px 20px;
                  background: var(--bg);
                  color: var(--text);
                  font-family: "Microsoft YaHei UI", "PingFang SC", "Noto Sans CJK SC", system-ui, -apple-system, sans-serif;
                  line-height: 1.65;
                }

                main {
                  width: 100%;
                  max-width: 720px;
                  background: var(--surface);
                  border: 1px solid var(--border);
                  border-radius: 20px;
                  padding: 32px 34px;
                  box-shadow: 0 12px 36px rgba(15, 42, 48, 0.08);
                }

                .badge {
                  display: inline-flex;
                  align-items: center;
                  gap: 8px;
                  padding: 5px 12px;
                  border-radius: 999px;
                  background: var(--surface-soft);
                  border: 1px solid var(--border);
                  color: var(--accent);
                  font-size: 13px;
                  font-weight: 600;
                }

                .dot {
                  width: 8px;
                  height: 8px;
                  border-radius: 999px;
                  background: var(--accent);
                  flex: 0 0 auto;
                }

                h1 {
                  margin: 16px 0 8px;
                  font-size: 24px;
                  line-height: 1.35;
                  letter-spacing: -0.01em;
                }

                .lead {
                  margin: 0 0 22px;
                  font-size: 15px;
                  color: var(--muted);
                }

                .rules {
                  list-style: none;
                  margin: 0;
                  padding: 0;
                  display: grid;
                  gap: 12px;
                }

                .rules li {
                  padding: 15px 18px;
                  border-radius: 14px;
                  background: var(--surface-soft);
                  border: 1px solid var(--border);
                }

                .rules h2 {
                  margin: 0 0 4px;
                  font-size: 15px;
                  font-weight: 700;
                  color: var(--text);
                }

                .rules p {
                  margin: 0;
                  font-size: 14px;
                  color: var(--muted);
                }

                .notice {
                  margin-top: 18px;
                  padding: 13px 16px;
                  border-radius: 12px;
                  background: var(--warn-bg);
                  border: 1px solid var(--warn-border);
                  color: var(--warn-text);
                  font-size: 13.5px;
                }

                footer {
                  margin-top: 22px;
                  padding-top: 14px;
                  border-top: 1px solid var(--border);
                  font-size: 12.5px;
                  color: var(--muted);
                }
              </style>
            </head>
            <body>
              <main>
                <div class="badge">
                  <span class="dot" aria-hidden="true"></span>
                  <span>择栖 ZeQi · 专用求职工作窗口</span>
                </div>
                <h1>这是您的择栖专用求职窗口，请勿在另一电脑浏览器重复登录</h1>
                <p class="lead">
                  本窗口顶栏带宋瓷天青色并标有「择栖专用」，方便和您日常浏览网页的浏览器区分。平时不用看时直接最小化放后台即可。
                </p>

                <ul class="rules">
                  <li>
                    <h2>1. 为什么职位原页和聊天页都在本窗口打开</h2>
                    <p>
                      Boss直聘、智联招聘等平台在同一时间只允许电脑网页端登录一处。如果在 Chrome、Edge 等其他电脑浏览器再次扫码登录，会直接把择栖这边的登录态顶下线，导致自动采集和打招呼中断。
                    </p>
                  </li>
                  <li>
                    <h2>2. 日常与 HR 聊天怎么最省心</h2>
                    <p>
                      随时回复 HR 推荐使用招聘平台手机 APP（手机端与电脑网页端互不顶号）；在电脑上查看原岗位或顺手回复时，直接在本窗口打开即可，无需二次扫码。
                    </p>
                  </li>
                  <li>
                    <h2>3. 自动采集与发送图片简历期间的小提醒</h2>
                    <p>
                      择栖正在发送带图片简历的招呼时，请稍等几秒完成送达回执，期间不要切走正在发送的聊天页签；遇到滑块或安全验证时也请在本窗口内完成，平时请保留本提醒页在最左侧。
                    </p>
                  </li>
                </ul>

                <aside class="notice" aria-label="关闭窗口提醒">
                  提示：平时不需要看画面时，请点右上角「最小化」而不是「关闭」。关闭整个窗口会暂停当前自动采集，下次启动采集或查看原页时择栖会自动重新打开。
                </aside>

                <footer>
                  择栖 ZeQi · 良禽择善木而栖 · 纯本机运行，所有登录凭据与个人数据仅保存在本机数据目录。
                </footer>
              </main>
            </body>
            </html>
            """;

    @GetMapping(value = GUIDE_PATH, produces = "text/html;charset=UTF-8")
    public ResponseEntity<String> controlledBrowserGuide(HttpServletRequest request) {
        if (!LocalAccessGuard.isLoopbackRequest(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .cacheControl(CacheControl.noStore())
                    .body("Forbidden");
        }
        return ResponseEntity.ok()
                .contentType(HTML_UTF8)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Frame-Options", "DENY")
                .header("Referrer-Policy", "no-referrer")
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .header("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
                .body(GUIDE_HTML);
    }
}
