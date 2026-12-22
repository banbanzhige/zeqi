'use client'

import React from 'react'

function renderInlineNodes(text: string): React.ReactNode[] {
  const tokens = text.split(/(\*\*[^*]+\*\*|`[^`]+`|\[待补充真实数据[^\]]*\])/g)
  return tokens.map((part, idx) => {
    if (!part) return null
    if (part.startsWith('**') && part.endsWith('**') && part.length > 4) {
      return (
        <strong key={idx} className="font-semibold text-slate-900 dark:text-slate-100">
          {part.slice(2, -2)}
        </strong>
      )
    }
    if (part.startsWith('`') && part.endsWith('`') && part.length > 2) {
      return (
        <code
          key={idx}
          className="rounded bg-muted px-1.5 py-0.5 text-[11.5px] font-mono text-primary"
        >
          {part.slice(1, -1)}
        </code>
      )
    }
    if (part.startsWith('[待补充真实数据') && part.endsWith(']')) {
      return (
        <span
          key={idx}
          className="inline-block rounded bg-amber-100 dark:bg-amber-950/60 border border-amber-300/80 dark:border-amber-700/60 px-1.5 py-0.2 text-[11.5px] font-semibold text-amber-900 dark:text-amber-300"
        >
          {part}
        </span>
      )
    }
    return <React.Fragment key={idx}>{part}</React.Fragment>
  })
}

export default function ResumeMarkdownPreview({
  markdown,
  className = '',
}: {
  markdown: string
  className?: string
}) {
  const trimmedAll = (markdown || '').trim()
  if (!trimmedAll) {
    return (
      <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 bg-slate-50/60 dark:bg-white/[0.02] p-8 text-center text-xs text-muted-foreground">
        暂无简历正文内容，可在编辑区输入 Markdown 或从左侧画像与项目块一键重排生成。
      </div>
    )
  }

  const lines = trimmedAll.replace(/\r\n/g, '\n').split('\n')
  const blocks: React.ReactNode[] = []
  let bullets: string[] = []
  let keySeq = 0

  const flushBullets = () => {
    if (bullets.length === 0) return
    const items = bullets
    bullets = []
    blocks.push(
      <ul key={`ul-${keySeq++}`} className="my-2 space-y-1.5 pl-4">
        {items.map((item, i) => (
          <li key={i} className="relative pl-2 text-[13px] leading-6 text-slate-700 dark:text-slate-200">
            <span className="absolute -left-2.5 top-2.5 h-1.5 w-1.5 rounded-full bg-primary/80" />
            {renderInlineNodes(item)}
          </li>
        ))}
      </ul>
    )
  }

  for (const rawLine of lines) {
    const line = rawLine.trim()
    if (!line) {
      flushBullets()
      continue
    }
    if (/^---+$/.test(line)) {
      flushBullets()
      blocks.push(<hr key={`hr-${keySeq++}`} className="my-3.5 border-slate-200 dark:border-white/10" />)
      continue
    }
    if (line.startsWith('# ')) {
      flushBullets()
      blocks.push(
        <h1
          key={`h1-${keySeq++}`}
          className="text-lg font-bold tracking-tight text-slate-900 dark:text-slate-100 pb-2 mb-3 border-b-2 border-primary/65"
        >
          {renderInlineNodes(line.slice(2).trim())}
        </h1>
      )
      continue
    }
    if (line.startsWith('## ')) {
      flushBullets()
      blocks.push(
        <h2
          key={`h2-${keySeq++}`}
          className="mt-4 mb-2 flex items-center gap-2 text-sm font-bold text-primary pb-1 border-b border-border/80"
        >
          <span className="h-3.5 w-1 rounded-full bg-primary" />
          <span>{renderInlineNodes(line.slice(3).trim())}</span>
        </h2>
      )
      continue
    }
    if (line.startsWith('### ')) {
      flushBullets()
      blocks.push(
        <h3
          key={`h3-${keySeq++}`}
          className="mt-3 mb-1 text-[13.5px] font-semibold text-slate-900 dark:text-slate-100"
        >
          {renderInlineNodes(line.slice(4).trim())}
        </h3>
      )
      continue
    }
    if (line.startsWith('> ')) {
      flushBullets()
      blocks.push(
        <blockquote
          key={`bq-${keySeq++}`}
          className="my-2 rounded-lg border-l-4 border-primary bg-muted/45 px-3 py-2 text-xs leading-5 text-slate-600 dark:text-slate-300"
        >
          {renderInlineNodes(line.slice(2).trim())}
        </blockquote>
      )
      continue
    }
    if (/^[-*•]\s+/.test(line)) {
      bullets.push(line.replace(/^[-*•]\s+/, '').trim())
      continue
    }
    flushBullets()
    blocks.push(
      <p key={`p-${keySeq++}`} className="my-1.5 text-[13px] leading-6 text-slate-700 dark:text-slate-200">
        {renderInlineNodes(line)}
      </p>
    )
  }
  flushBullets()

  return (
    <div
      className={`rounded-xl border border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#111622] px-6 py-5 shadow-xs privacy-mask-strong ${className}`}
    >
      {blocks}
    </div>
  )
}
