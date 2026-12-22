/**
 * R3：将岗位定制版简历 Markdown 安全渲染为纯净 A4 打印页并拉起浏览器打印 / 另存为 PDF。
 * 零第三方依赖，所有文本严格 HTML 转义，防止 XSS 注入。
 * 支持本机浏览器本地存储的「导出抬头联系方式」，仅在打印/存 PDF 最后一步还原脱敏占位符，绝不外发至 AI。
 */

export const LOCAL_PRINT_CONTACT_STORAGE_KEY = "zeqi_resume_print_contact_v1"

export interface LocalPrintContact {
  name: string
  phone: string
  email: string
  wechat: string
  city: string
}

export const EMPTY_LOCAL_PRINT_CONTACT: LocalPrintContact = {
  name: "",
  phone: "",
  email: "",
  wechat: "",
  city: "",
}

export function parseLocalPrintContact(raw: string | null): LocalPrintContact {
  if (!raw) return { ...EMPTY_LOCAL_PRINT_CONTACT }
  try {
    const parsed = JSON.parse(raw) as Partial<LocalPrintContact>
    return {
      name: typeof parsed.name === "string" ? parsed.name.trim() : "",
      phone: typeof parsed.phone === "string" ? parsed.phone.trim() : "",
      email: typeof parsed.email === "string" ? parsed.email.trim() : "",
      wechat: typeof parsed.wechat === "string" ? parsed.wechat.trim() : "",
      city: typeof parsed.city === "string" ? parsed.city.trim() : "",
    }
  } catch {
    return { ...EMPTY_LOCAL_PRINT_CONTACT }
  }
}

export function loadLocalPrintContact(): LocalPrintContact {
  if (typeof window === "undefined") return { ...EMPTY_LOCAL_PRINT_CONTACT }
  try {
    return parseLocalPrintContact(window.localStorage.getItem(LOCAL_PRINT_CONTACT_STORAGE_KEY))
  } catch {
    return { ...EMPTY_LOCAL_PRINT_CONTACT }
  }
}

export function saveLocalPrintContact(contact: LocalPrintContact): LocalPrintContact {
  const cleaned: LocalPrintContact = {
    name: contact.name.trim(),
    phone: contact.phone.trim(),
    email: contact.email.trim(),
    wechat: contact.wechat.trim(),
    city: contact.city.trim(),
  }
  if (typeof window !== "undefined") {
    try {
      if (hasLocalPrintContact(cleaned)) {
        window.localStorage.setItem(LOCAL_PRINT_CONTACT_STORAGE_KEY, JSON.stringify(cleaned))
      } else {
        window.localStorage.removeItem(LOCAL_PRINT_CONTACT_STORAGE_KEY)
      }
      window.dispatchEvent(new Event("zeqi-local-storage-change"))
    } catch {
      // ignore storage errors
    }
  }
  return cleaned
}

export function hasLocalPrintContact(contact?: LocalPrintContact | null): boolean {
  if (!contact) return false
  return Boolean(
    contact.name.trim() ||
      contact.phone.trim() ||
      contact.email.trim() ||
      contact.wechat.trim() ||
      contact.city.trim()
  )
}

function stripLegacyContactPrompt(text: string): string {
  if (!text.includes("投递前请补回")) return text
  return text
    .split("\n")
    .map((line) => {
      if (!line.includes("投递前请补回")) return line
      const cleaned = line
        .replace(/(?:\s*\|\s*)?联系方式\s*[:：]\s*\[投递前请补回[^\]]*\](?:\s*\|\s*)?/g, " | ")
        .replace(/^(>\s*)\|\s*/, "$1")
        .replace(/\s*\|\s*$/, "")
        .replace(/\s*\|\s*\|\s*/g, " | ")
        .trim()
      return cleaned === ">" ? "" : cleaned
    })
    .filter((line, idx, arr) => !(line === "" && arr[idx - 1] === ""))
    .join("\n")
}

/**
 * 仅用于本机打印 / 导出正式 PDF、.md 或图片简历：
 * 1) 按 ResumeSanitizer 精确占位符还原已填写的真实联系方式，并清理旧版遗留的「[投递前请补回...]」提示；
 * 2) 若用户配置了抬头资料但正文中未包含对应联系方式，返回可直接渲染在 H1 标题下方的联系抬头项。
 */
export function hydrateMarkdownForLocalExport(
  markdown: string,
  contact: LocalPrintContact
): { markdown: string; headerMetaItems: string[] } {
  let text = markdown.replace(/\r\n/g, "\n").replace(/\r/g, "\n")
  let replacedName = false
  let replacedPhone = false
  let replacedEmail = false
  let replacedWechat = false

  if (contact.name) {
    if (/\[已脱敏姓名\]/.test(text)) {
      text = text.replace(/\[已脱敏姓名\]/g, () => contact.name)
      replacedName = true
    }
  }
  if (contact.phone) {
    if (/\[已脱敏(?:手机号|手机|电话)\]/.test(text)) {
      text = text.replace(/\[已脱敏(?:手机号|手机|电话)\]/g, () => contact.phone)
      replacedPhone = true
    }
  }
  if (contact.email) {
    if (/\[已脱敏邮箱\]/.test(text)) {
      text = text.replace(/\[已脱敏邮箱\]/g, () => contact.email)
      replacedEmail = true
    }
  }
  if (contact.wechat) {
    text = text.replace(
      /(qq(?:\s*(?:账号|号|id))?(?:\s*[:：=]\s*|\s+))?\[已脱敏(?:即时通讯账号|微信)\]/gi,
      (match, qqPrefix: string | undefined) => {
        if (qqPrefix) return match
        replacedWechat = true
        return contact.wechat
      }
    )
  }

  text = stripLegacyContactPrompt(text)

  // 若用户填了抬头资料且正文前部未出现对应联系方式，则在打印版/导出稿顶部自动生成清爽的商务抬头栏
  const headerZone = text.split("\n").slice(0, 8).join("\n")
  const headerMetaItems: string[] = []
  if (contact.name && !replacedName && !headerZone.includes(contact.name)) {
    headerMetaItems.push(contact.name)
  }
  if (contact.phone && !replacedPhone && !text.includes(contact.phone)) {
    headerMetaItems.push(`电话：${contact.phone}`)
  }
  if (contact.email && !replacedEmail && !text.includes(contact.email)) {
    headerMetaItems.push(`邮箱：${contact.email}`)
  }
  if (contact.wechat && !replacedWechat && !text.includes(contact.wechat)) {
    headerMetaItems.push(`微信：${contact.wechat}`)
  }
  if (contact.city && !headerZone.includes(contact.city)) {
    headerMetaItems.push(`城市：${contact.city}`)
  }

  return { markdown: text, headerMetaItems }
}

/**
 * 为本地导出 `.md` 文件生成带本机抬头联系方式的纯净 Markdown（绝不改写数据库脱敏底稿，绝不外发 AI）。
 */
export function buildLocalExportMarkdown(
  markdown: string,
  contactOverride?: LocalPrintContact | null
): string {
  const contact =
    contactOverride !== undefined ? (contactOverride ?? EMPTY_LOCAL_PRINT_CONTACT) : loadLocalPrintContact()
  const hydrated = hydrateMarkdownForLocalExport(markdown, contact)
  if (hydrated.headerMetaItems.length === 0) {
    return hydrated.markdown.trim()
  }
  const contactLine = `> ${hydrated.headerMetaItems.join(" | ")}`
  const lines = hydrated.markdown.split("\n")
  const h1Index = lines.findIndex((l) => l.trim().startsWith("# "))
  if (h1Index >= 0) {
    const before = lines.slice(0, h1Index + 1)
    const after = lines.slice(h1Index + 1)
    while (after.length > 0 && after[0].trim() === "") after.shift()
    return [...before, "", contactLine, ...(after.length > 0 ? ["", ...after] : [])].join("\n").trim()
  }
  return `${contactLine}\n\n${hydrated.markdown}`.trim()
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;")
}

function renderInlineMarkdown(raw: string): string {
  let s = escapeHtml(raw)
  s = s.replace(/`([^`]+)`/g, "<code>$1</code>")
  s = s.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
  s = s.replace(/\[待补充真实数据([^\]]*)\]/g, '<span class="placeholder">[待补充真实数据$1]</span>')
  return s
}

function markdownToCleanPrintHtml(markdown: string, headerMetaItems: string[]): string {
  const lines = markdown.replace(/\r\n/g, "\n").split("\n")
  const out: string[] = []
  let inList = false
  let injectedHeaderMeta = false

  const contactBarHtml =
    headerMetaItems.length > 0
      ? `<div class="contact-bar">${headerMetaItems.map((item) => `<span>${escapeHtml(item)}</span>`).join('<span class="sep">·</span>')}</div>`
      : ""

  const closeList = () => {
    if (inList) {
      out.push("</ul>")
      inList = false
    }
  }

  for (const rawLine of lines) {
    const trimmed = rawLine.trim()
    if (!trimmed) {
      closeList()
      continue
    }
    if (/^---+$/.test(trimmed)) {
      closeList()
      out.push("<hr />")
      continue
    }
    if (trimmed.startsWith("# ")) {
      closeList()
      out.push(`<h1>${renderInlineMarkdown(trimmed.slice(2).trim())}</h1>`)
      if (contactBarHtml && !injectedHeaderMeta) {
        out.push(contactBarHtml)
        injectedHeaderMeta = true
      }
      continue
    }
    if (trimmed.startsWith("## ")) {
      closeList()
      out.push(`<h2>${renderInlineMarkdown(trimmed.slice(3).trim())}</h2>`)
      continue
    }
    if (trimmed.startsWith("### ")) {
      closeList()
      out.push(`<h3>${renderInlineMarkdown(trimmed.slice(4).trim())}</h3>`)
      continue
    }
    if (trimmed.startsWith("> ")) {
      closeList()
      out.push(`<blockquote>${renderInlineMarkdown(trimmed.slice(2).trim())}</blockquote>`)
      continue
    }
    if (/^[-*•]\s+/.test(trimmed)) {
      if (!inList) {
        out.push("<ul>")
        inList = true
      }
      out.push(`<li>${renderInlineMarkdown(trimmed.replace(/^[-*•]\s+/, ""))}</li>`)
      continue
    }
    closeList()
    out.push(`<p>${renderInlineMarkdown(trimmed)}</p>`)
  }
  closeList()

  if (contactBarHtml && !injectedHeaderMeta) {
    out.unshift(contactBarHtml)
  }
  return out.join("\n")
}

function buildPrintHtml(docTitle: string, markdown: string, headerMetaItems: string[]): string {
  const safeTitle = escapeHtml(docTitle || "岗位定制版简历")
  const bodyHtml = markdownToCleanPrintHtml(markdown, headerMetaItems)

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8" />
  <title>${safeTitle}</title>
  <style>
    @page { size: A4; margin: 14mm 15mm; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      padding: 24px 32px;
      font-family: "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Noto Sans CJK SC", system-ui, -apple-system, sans-serif;
      color: #182230;
      background: #ffffff;
      font-size: 13px;
      line-height: 1.68;
    }
    .page { max-width: 780px; margin: 0 auto; }
    h1 {
      font-size: 20px;
      margin: 0 0 6px 0;
      color: #0f172a;
      letter-spacing: 0.02em;
    }
    .contact-bar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
      margin: 0 0 12px 0;
      font-size: 12px;
      color: #475569;
    }
    .contact-bar .sep { color: #cbd5e1; }
    h2 {
      font-size: 14.5px;
      margin: 18px 0 8px 0;
      padding-bottom: 4px;
      border-bottom: 1.5px solid #1e3a5f;
      color: #1e3a5f;
      page-break-after: avoid;
    }
    h3 {
      font-size: 13.5px;
      margin: 12px 0 4px 0;
      color: #0f172a;
      page-break-after: avoid;
    }
    blockquote {
      margin: 0 0 12px 0;
      padding: 8px 12px;
      border-left: 3px solid #1e3a5f;
      background: #f8fafc;
      color: #475569;
      font-size: 12px;
    }
    p { margin: 6px 0; }
    ul { margin: 4px 0 8px 0; padding-left: 18px; }
    li { margin: 3px 0; }
    hr { border: none; border-top: 1px dashed #cbd5e1; margin: 18px 0; }
    code {
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      background: #f1f5f9;
      padding: 1px 4px;
      border-radius: 3px;
      font-size: 12px;
    }
    .placeholder {
      background: #fef3c7;
      color: #92400e;
      padding: 0 4px;
      border-radius: 3px;
      font-weight: 600;
    }
    @media print {
      body { padding: 0; }
    }
  </style>
</head>
<body>
  <div class="page">
    ${bodyHtml}
  </div>
</body>
</html>`
}

export function printTailoredResumeMarkdown(
  docTitle: string,
  markdown: string,
  contactOverride?: LocalPrintContact | null
): string | null {
  if (!markdown.trim()) return "没有可打印的简历正文"
  if (typeof document === "undefined") return "当前环境无法打印，请复制正文后在文档工具中导出"

  const contact = contactOverride !== undefined ? (contactOverride ?? EMPTY_LOCAL_PRINT_CONTACT) : loadLocalPrintContact()
  const hydrated = hydrateMarkdownForLocalExport(markdown, contact)

  const frame = document.createElement("iframe")
  frame.title = "简历打印"
  frame.tabIndex = -1
  frame.setAttribute("aria-hidden", "true")
  frame.style.cssText = "position:fixed;width:0;height:0;border:0;opacity:0;pointer-events:none"
  try {
    document.body.appendChild(frame)
    const printWindow = frame.contentWindow
    if (!printWindow || typeof printWindow.print !== "function") {
      frame.remove()
      return "当前环境无法打开打印窗口，请复制正文后在文档工具中导出"
    }
    const printDocument = printWindow.document
    printDocument.open()
    printDocument.write(buildPrintHtml(docTitle, hydrated.markdown, hydrated.headerMetaItems))
    printDocument.close()
    printWindow.addEventListener("afterprint", () => frame.remove(), { once: true })
    printWindow.print()
    window.setTimeout(() => frame.remove(), 120_000)
    return null
  } catch {
    frame.remove()
    return "打开打印窗口失败，请重试或复制正文后在文档工具中导出"
  }
}
