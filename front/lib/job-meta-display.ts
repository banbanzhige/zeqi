const EXP_OR_EDU_TOKEN_RE =
  /博士|硕士|本科|大专|中专|中技|高中|初中|学历不限|无需经验|经验不限|年经验|年以上|在校|应届|^[0-9]+[-~～至][0-9]+年$/

function normalizeMetaToken(raw?: string | null): string {
  return (raw || '')
    .replace(/\u00a0/g, ' ')
    .replace(/\s+/g, '')
    .trim()
    .toLowerCase()
}

/**
 * 清洗并格式化岗位地点文案：
 * 1. 兜底清洗历史 51job 详情页 `.msg.ltype` 无 `|` 分隔时整串混入 `job_area` 的脏值（如「杭州-萧山区 无需经验 大专 英语良好」）；
 * 2. 若 `location` 已包含 `district`（如「杭州-萧山区」已含「萧山区」），不再重复拼接「· 萧山区」。
 */
export function formatJobLocationDisplay(
  location?: string | null,
  district?: string | null,
  experience?: string | null,
  degree?: string | null,
  emptyFallback = '-'
): string {
  const rawLoc = (location || '').replace(/\u00a0/g, ' ').trim()
  const expNorm = normalizeMetaToken(experience)
  const eduNorm = normalizeMetaToken(degree)

  let cleanLoc = rawLoc
  if (rawLoc) {
    const parts = rawLoc.includes('|') || rawLoc.includes('｜')
      ? rawLoc.split(/[|｜]/).map((s) => s.trim()).filter(Boolean)
      : rawLoc.split(/\s+/).filter(Boolean)
    if (parts.length > 1) {
      const hasPollutedMeta = parts.slice(1).some((token) => {
        const norm = normalizeMetaToken(token)
        return (
          (expNorm && norm === expNorm) ||
          (eduNorm && norm === eduNorm) ||
          EXP_OR_EDU_TOKEN_RE.test(token)
        )
      })
      if (hasPollutedMeta || rawLoc.includes('|') || rawLoc.includes('｜')) {
        cleanLoc = parts[0]
      }
    }
  }

  const cleanDist = (district || '').replace(/\u00a0/g, ' ').trim()
  if (cleanDist && cleanLoc) {
    return cleanLoc.includes(cleanDist) ? cleanLoc : `${cleanLoc} · ${cleanDist}`
  }
  return cleanLoc || cleanDist || emptyFallback
}

/**
 * 过滤岗位标签中与独立元信息（经验 / 学历 / 地区）完全重复或大小写重复的项，避免前端标签行双显。
 */
export function filterRedundantJobLabels(
  labels?: string[] | null,
  meta?: {
    experience?: string | null
    degree?: string | null
    location?: string | null
    district?: string | null
  }
): string[] {
  if (!labels || labels.length === 0) return []
  const excluded = new Set<string>()
  const addExcluded = (val?: string | null) => {
    const norm = normalizeMetaToken(val)
    if (norm) excluded.add(norm)
  }
  addExcluded(meta?.experience)
  addExcluded(meta?.degree)
  addExcluded(meta?.location)
  addExcluded(meta?.district)
  const cleanLoc = formatJobLocationDisplay(meta?.location, null, meta?.experience, meta?.degree, '')
  addExcluded(cleanLoc)

  const seen = new Set<string>()
  const out: string[] = []
  for (const raw of labels) {
    const trimmed = (raw || '').replace(/\u00a0/g, ' ').trim()
    const norm = normalizeMetaToken(trimmed)
    if (!norm || excluded.has(norm) || seen.has(norm)) continue
    seen.add(norm)
    out.push(trimmed)
  }
  return out
}
