"use client"

import { normalizePlatformId, type PlatformId } from "@/lib/platforms"
import { cn } from "@/lib/utils"

interface PlatformBadgeSpec {
  char: string
  label: string
  from: string
  to: string
  numeric?: boolean
}

const BADGE_SANS_FONT =
  '"PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans SC", -apple-system, BlinkMacSystemFont, sans-serif'
const BADGE_NUMERIC_FONT =
  '-apple-system, BlinkMacSystemFont, "Segoe UI", "Inter", "Microsoft YaHei UI", sans-serif'

const PLATFORM_BADGE_META: Record<PlatformId, PlatformBadgeSpec> = {
  boss: {
    char: "直",
    label: "Boss直聘",
    from: "#0D9488",
    to: "#0F766E",
  },
  zhilian: {
    char: "智",
    label: "智联招聘",
    from: "#2563EB",
    to: "#1D4ED8",
  },
  liepin: {
    char: "猎",
    label: "猎聘",
    from: "#E11D48",
    to: "#BE123C",
  },
  job51: {
    char: "51",
    label: "51job",
    from: "#EA580C",
    to: "#C2410C",
    numeric: true,
  },
  soe: {
    char: "央",
    label: "央国企招聘",
    from: "#92400E",
    to: "#78350F",
  },
  wpin: {
    char: "外",
    label: "外聘网",
    from: "#FF5B34",
    to: "#E64A27",
  },
  gxrc: {
    char: "桂",
    label: "广西人才网",
    from: "#059669",
    to: "#047857",
  },
}

/**
 * 招聘平台原创标识 ——「实色无框粗体单字标」
 *
 * 使用原生 HTML 文本 + CSS 容器字号（cqw）渲染，在 Windows 14–28px 小尺寸下走系统原生
 * 字体像素对齐（DirectWrite），彻底避免 SVG 缩放发糊，同时零第三方官方 Logo 图片依赖。
 */
export default function PlatformBrandLogo({
  platform,
  className = "h-8 w-8",
  description,
}: {
  platform: string
  className?: string
  description?: string
}) {
  const pid = normalizePlatformId(platform)
  const meta = PLATFORM_BADGE_META[pid]
  const label = description ?? meta.label

  return (
    <span
      role="img"
      aria-label={label}
      title={label}
      style={{
        backgroundImage: `linear-gradient(135deg, ${meta.from} 0%, ${meta.to} 100%)`,
        containerType: "inline-size",
      }}
      className={cn(
        "inline-flex items-center justify-center shrink-0 select-none overflow-hidden rounded-[26%] text-white shadow-[inset_0_1px_0_rgba(255,255,255,0.22)]",
        className
      )}
    >
      <span
        aria-hidden="true"
        style={{
          fontSize: meta.numeric ? "56cqw" : "64cqw",
          letterSpacing: meta.numeric ? "-0.05em" : "0",
          fontFamily: meta.numeric ? BADGE_NUMERIC_FONT : BADGE_SANS_FONT,
        }}
        className="font-bold leading-none"
      >
        {meta.char}
      </span>
    </span>
  )
}
