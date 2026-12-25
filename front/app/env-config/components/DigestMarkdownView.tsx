'use client'

import { Fragment, type ReactNode } from 'react'
import { ExternalLink } from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import type { PlatformId } from '@/lib/platforms'

interface DigestMarkdownViewProps {
  markdown: string
  privacyMask?: boolean
  emptyText?: string
}

const SOE_PUBLIC_DOMAINS = [
  'sydw.gxrc.com',
  'iguopin.com',
  'ncss.cn',
  'zhiye.com',
  'wecruit.hotjob.cn',
]

const CONTROLLED_DOMAIN_PLATFORM: ReadonlyArray<{ domain: string; platform: string }> = [
  { domain: 'zhipin.com', platform: 'boss' },
  { domain: 'zhaopin.com', platform: 'zhilian' },
  { domain: 'liepin.com', platform: 'liepin' },
  { domain: '51job.com', platform: '51job' },
  { domain: 'wpinjobs.com', platform: 'wpin' },
  { domain: 'gxrc.com', platform: 'gxrc' },
]

function matchesDomain(hostname: string, domain: string): boolean {
  return hostname === domain || hostname.endsWith(`.${domain}`)
}

/**
 * 校验简报内的招聘平台链接，并识别归属平台：
 * // [PIT-08] 商业登录型平台必须走择栖专用受控窗口打开，严禁走系统默认浏览器诱发重复扫码顶号（2026-12-21 真机实证）
 * - 免登录公开源（含 sydw.gxrc.com）显式归类为 soe，交由系统浏览器打开，不唤起受控浏览器。
 */
function resolveTrustedRecruitmentLink(raw: string): { href: string; platform: string } | null {
  try {
    const url = new URL(raw.trim())
    if (url.protocol !== 'https:' || url.username || url.password || url.port) return null
    const host = url.hostname.toLowerCase().replace(/\.+$/, '')
    if (SOE_PUBLIC_DOMAINS.some((domain) => matchesDomain(host, domain))) {
      return { href: url.href, platform: 'soe' }
    }
    const controlled = CONTROLLED_DOMAIN_PLATFORM.find(({ domain }) => matchesDomain(host, domain))
    if (controlled) {
      return { href: url.href, platform: controlled.platform }
    }
    return null
  } catch {
    return null
  }
}

const PLATFORM_TAG_ALIASES: Record<string, PlatformId> = {
  boss: 'boss',
  'boss直聘': 'boss',
  '智联': 'zhilian',
  '智联招聘': 'zhilian',
  '猎聘': 'liepin',
  '51job': 'job51',
  '前程无忧': 'job51',
  '央国企': 'soe',
  '央国企招聘': 'soe',
  '外聘': 'wpin',
  '外聘网': 'wpin',
  '广西人才': 'gxrc',
  '广西人才网': 'gxrc',
}

function parsePlatformTag(rawTag: string): { platform: PlatformId; suffix: string } | null {
  const trimmed = rawTag.trim()
  const sepIdx = trimmed.indexOf('·')
  const head = (sepIdx >= 0 ? trimmed.slice(0, sepIdx) : trimmed).trim()
  const suffix = (sepIdx >= 0 ? trimmed.slice(sepIdx + 1) : '').trim()
  const platform = PLATFORM_TAG_ALIASES[head.toLowerCase()]
  if (!platform) return null
  return { platform, suffix }
}

function startsWithPlatformTag(text: string): boolean {
  const m = /^\*\*\[([^\]]+)\]\*\*/.exec(text.trim())
  return Boolean(m && parsePlatformTag(m[1]))
}

function renderInline(text: string): ReactNode[] {
  const nodes: ReactNode[] = []
  // 匹配：[链接文本](url) | **粗体** | `代码`
  const tokenRegex = /(\[[^\]]+\]\([^)]+\)|\*\*[^*]+\*\*|`[^`]+`)/g
  let lastIndex = 0
  let match: RegExpExecArray | null
  let keySeq = 0

  while ((match = tokenRegex.exec(text)) !== null) {
    if (match.index > lastIndex) {
      nodes.push(<Fragment key={`t-${keySeq++}`}>{text.slice(lastIndex, match.index)}</Fragment>)
    }
    const token = match[0]
    if (token.startsWith('[')) {
      const m = /^\[([^\]]+)\]\(([^)]+)\)$/.exec(token)
      const resolved = m ? resolveTrustedRecruitmentLink(m[2]) : null
      if (m && resolved) {
        nodes.push(
          <a
            key={`a-${keySeq++}`}
            href={resolved.href}
            target="_blank"
            rel="noopener noreferrer"
            onClick={(e) => handleControlledJobLinkClick(e, resolved.href, resolved.platform)}
            title={
              resolved.platform === 'soe'
                ? '在浏览器中打开官方招聘原页'
                : '在择栖专用窗口中打开（保持登录态不顶号）'
            }
            className="inline-flex items-center gap-0.5 font-medium text-primary underline decoration-primary/35 underline-offset-2 hover:decoration-primary transition-colors"
          >
            <span>{m[1]}</span>
            <ExternalLink className="h-3 w-3 shrink-0 opacity-75" aria-hidden="true" />
          </a>
        )
      } else {
        nodes.push(<Fragment key={`lt-${keySeq++}`}>{m ? m[1] : token}</Fragment>)
      }
    } else if (token.startsWith('**') && token.endsWith('**')) {
      const inner = token.slice(2, -2)
      const isTagLike = inner.startsWith('[') && inner.endsWith(']') && !inner.includes('](')
      if (isTagLike) {
        const tagText = inner.slice(1, -1)
        const parsedPlatform = parsePlatformTag(tagText)
        if (parsedPlatform) {
          nodes.push(
            <span
              key={`ptag-${keySeq++}`}
              className="mr-1.5 inline-flex items-center gap-1 align-text-bottom"
            >
              <PlatformBrandLogo
                platform={parsedPlatform.platform}
                className="h-4 w-4 rounded-[4px] shrink-0"
              />
              {parsedPlatform.suffix && (
                <span className="inline-flex items-center rounded-md bg-primary/10 px-1.5 py-0.2 text-[11px] font-semibold text-primary">
                  {parsedPlatform.suffix}
                </span>
              )}
            </span>
          )
        } else {
          nodes.push(
            <span
              key={`tag-${keySeq++}`}
              className="mr-1 inline-flex items-center rounded-md bg-primary/10 px-1.5 py-0.2 text-[11px] font-semibold text-primary"
            >
              {tagText}
            </span>
          )
        }
      } else {
        nodes.push(
          <strong key={`b-${keySeq++}`} className="font-semibold text-foreground">
            {renderInline(inner)}
          </strong>
        )
      }
    } else if (token.startsWith('`') && token.endsWith('`')) {
      nodes.push(
        <code
          key={`c-${keySeq++}`}
          className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[11px] font-mono text-foreground"
        >
          {token.slice(1, -1)}
        </code>
      )
    }
    lastIndex = match.index + token.length
  }

  if (lastIndex < text.length) {
    nodes.push(<Fragment key={`e-${keySeq++}`}>{text.slice(lastIndex)}</Fragment>)
  }
  return nodes
}

interface DigestSection {
  heading?: string
  items: Array<{ type: 'bullet' | 'numbered' | 'quote' | 'paragraph'; index?: string; text: string }>
}

function parseSections(markdown: string): DigestSection[] {
  const sections: DigestSection[] = []
  let current: DigestSection = { items: [] }

  for (const rawLine of markdown.replace(/\r\n/g, '\n').split('\n')) {
    const line = rawLine.trim()
    if (!line || line === '---' || line === '***') continue

    if (line.startsWith('### ') || line.startsWith('## ') || line.startsWith('# ')) {
      if (current.heading || current.items.length > 0) {
        sections.push(current)
      }
      current = {
        heading: line.replace(/^#{1,3}\s+/, '').trim(),
        items: [],
      }
      continue
    }

    if (line.startsWith('- ') || line.startsWith('* ')) {
      current.items.push({ type: 'bullet', text: line.slice(2).trim() })
      continue
    }

    const numMatch = /^(\d+)\.\s+(.*)$/.exec(line)
    if (numMatch) {
      current.items.push({ type: 'numbered', index: numMatch[1], text: numMatch[2].trim() })
      continue
    }

    if (line.startsWith('> ')) {
      current.items.push({ type: 'quote', text: line.slice(2).trim() })
      continue
    }

    current.items.push({ type: 'paragraph', text: line })
  }

  if (current.heading || current.items.length > 0) {
    sections.push(current)
  }
  return sections
}

/**
 * 面向普通求职者的每日简报结构化排版视图（0 dangerouslySetInnerHTML，链接直达受控/外部聊天与岗位页）。
 */
export default function DigestMarkdownView({
  markdown,
  privacyMask = false,
  emptyText = '当前时段暂无新增岗位或待跟进提醒，保持节奏即可。',
}: DigestMarkdownViewProps) {
  const sections = parseSections(markdown || '')
  if (sections.length === 0) {
    return (
      <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/12 bg-slate-50/60 dark:bg-white/[0.02] px-4 py-8 text-center text-xs text-muted-foreground">
        {emptyText}
      </div>
    )
  }

  return (
    <div className={`space-y-3 ${privacyMask ? 'privacy-mask' : ''}`}>
      {sections.map((section, idx) => (
        <div
          key={`${section.heading || 'intro'}-${idx}`}
          className="rounded-xl border border-slate-200/80 dark:border-white/[0.09] bg-white/95 dark:bg-[#151c28] px-4 py-3 space-y-2"
        >
          {section.heading && (
            <div className="flex items-center gap-2 text-xs font-semibold text-foreground">
              <span className="h-3.5 w-1 rounded-full bg-primary/80 shrink-0" />
              <span>{section.heading}</span>
            </div>
          )}

          <div className="space-y-1.5">
            {section.items.map((item, itemIdx) => {
              const prevItem = itemIdx > 0 ? section.items[itemIdx - 1] : null
              if (item.type === 'quote') {
                return (
                  <div
                    key={itemIdx}
                    className={`rounded-lg border-l-2 border-primary/45 bg-primary/[0.04] px-3 py-1.5 text-xs text-muted-foreground leading-relaxed ${
                      prevItem?.type === 'numbered' ? 'ml-6 -mt-0.5 mb-1.5' : ''
                    }`}
                  >
                    {renderInline(item.text)}
                  </div>
                )
              }
              if (item.type === 'numbered') {
                return (
                  <div
                    key={itemIdx}
                    className="flex items-start gap-2 rounded-lg px-2 py-1 text-xs leading-5 text-foreground/95"
                  >
                    <span className="mt-0.5 inline-flex h-4 min-w-[18px] items-center justify-center rounded-full bg-primary/12 px-1 text-[10.5px] font-semibold text-primary tabular-nums shrink-0">
                      {item.index}
                    </span>
                    <div className="min-w-0 flex-1 break-words">{renderInline(item.text)}</div>
                  </div>
                )
              }
              if (item.type === 'bullet') {
                const hasLeadingPlatformLogo = startsWithPlatformTag(item.text)
                return (
                  <div
                    key={itemIdx}
                    className="flex items-start gap-2 rounded-lg px-2 py-1 text-xs leading-5 text-foreground/90 hover:bg-slate-50/90 dark:hover:bg-white/[0.03] transition-colors"
                  >
                    {!hasLeadingPlatformLogo && (
                      <span className="mt-2 h-1.5 w-1.5 rounded-full bg-primary/60 shrink-0" />
                    )}
                    <div className="min-w-0 flex-1 break-words">{renderInline(item.text)}</div>
                  </div>
                )
              }
              return (
                <p key={itemIdx} className="text-xs leading-relaxed text-muted-foreground break-words">
                  {renderInline(item.text)}
                </p>
              )
            })}
          </div>
        </div>
      ))}
    </div>
  )
}
