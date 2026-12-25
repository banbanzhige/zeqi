const INLINE_EXP_RE =
  /(?:无需经验|无工作经验|经验不限|在校生\/应届生|在校\/应届|应届毕业生|应届生|在校生|[0-9]+\s*[-~～至]\s*[0-9]+\s*年(?:工作)?(?:经验)?|[0-9]+\s*年(?:及以上|以上|以下|以内|工作经验|经验)?)/
const INLINE_EDU_RE =
  /(?:中技\/中专|中专\/中技|中专\/高中|高中\/中专|(?:大专|本科|硕士|博士|中专|中技|高中|初中)(?:及以上|以上)?|学历不限)/
const INLINE_NOISE_RE = /(?:招(?:若干|[0-9]+)人|(?:[0-9]{2,4}-)?[0-9]{1,2}-[0-9]{1,2}发布|今日发布|刚刚发布)/
const PURE_EXP_RE = new RegExp(`^${INLINE_EXP_RE.source}$`)
const PURE_EDU_RE = new RegExp(`^${INLINE_EDU_RE.source}$`)
const PURE_NOISE_RE = new RegExp(`^${INLINE_NOISE_RE.source}$`)
const NON_AREA_META_RE =
  /^(?:(?:客户公司|客户企业|入职公司|用工单位|代招企业|代招公司|招聘企业|合作企业|所属公司|公司名称|工作性质|职位类型)\s*[:：].*|.*[:：].*|.{4,}(?:有限公司|有限责任公司|股份有限公司|集团有限公司)|全职|兼职|实习|校园招聘|社会招聘)$/

function isNonAreaToken(token: string): boolean {
  const t = token.trim()
  return !t || PURE_NOISE_RE.test(t) || NON_AREA_META_RE.test(t)
}

function normalizeMetaToken(raw?: string | null): string {
  return (raw || '')
    .replace(/\u00a0/g, ' ')
    .replace(/\s+/g, '')
    .trim()
    .toLowerCase()
}

export interface CleanJobMeta {
  location: string
  experience: string
  degree: string
}

/**
 * 清洗并兜底还原岗位地点 / 经验 / 学历元信息：
 * 1. 兼容 51job 历史脏 `job_area`（含 `\n`、`|`、空格分隔、RPO 前置「客户公司：...」及 `.textContent` 无缝粘连如「杭州-钱塘区2年及以上本科招1人」），
 *    拆分出干净地区的同时，若 `experience`/`degree` 为空则自动补回，避免切掉脏串后丢失学历与经验；
 * 2. 若 `location` 已包含 `district`（如「杭州-萧山区」已含「萧山区」），不再重复拼接「· 萧山区」。
 */
export function extractCleanJobMeta(
  location?: string | null,
  district?: string | null,
  experience?: string | null,
  degree?: string | null,
  emptyFallback = '-'
): CleanJobMeta {
  const rawLoc = (location || '').replace(/\u00a0/g, ' ').trim()
  let resolvedExp = (experience || '').replace(/\u00a0/g, ' ').trim()
  let resolvedEdu = (degree || '').replace(/\u00a0/g, ' ').trim()
  let cleanLoc = rawLoc

  if (rawLoc) {
    const hasPipe = rawLoc.includes('|') || rawLoc.includes('｜')
    const primarySegments = rawLoc.split(/[|｜\r\n]+/).map((s) => s.trim()).filter(Boolean)
    const tokens: string[] = []
    for (const seg of primarySegments) {
      if (hasPipe) {
        tokens.push(seg)
      } else {
        tokens.push(...seg.split(/\s+/).filter(Boolean))
      }
    }

    const hasPollutedMeta =
      hasPipe ||
      /[\r\n]/.test(rawLoc) ||
      NON_AREA_META_RE.test(rawLoc) ||
      INLINE_EXP_RE.test(rawLoc) ||
      INLINE_EDU_RE.test(rawLoc) ||
      INLINE_NOISE_RE.test(rawLoc)

    if (hasPollutedMeta && tokens.length > 0) {
      let extractedArea = ''
      let sawExpOrEdu = false
      for (const token of tokens) {
        if (isNonAreaToken(token)) continue
        if (PURE_EDU_RE.test(token)) {
          if (!resolvedEdu) resolvedEdu = token
          sawExpOrEdu = true
          continue
        }
        if (PURE_EXP_RE.test(token)) {
          if (!resolvedExp) resolvedExp = token
          sawExpOrEdu = true
          continue
        }
        const expM = INLINE_EXP_RE.exec(token)
        const eduM = INLINE_EDU_RE.exec(token)
        const noiseM = INLINE_NOISE_RE.exec(token)
        if (expM || eduM || noiseM) {
          let cutAt = token.length
          if (expM) {
            if (!resolvedExp) resolvedExp = expM[0].replace(/\s+/g, '')
            cutAt = Math.min(cutAt, expM.index)
            sawExpOrEdu = true
          }
          if (eduM) {
            if (!resolvedEdu) resolvedEdu = eduM[0].replace(/\s+/g, '')
            cutAt = Math.min(cutAt, eduM.index)
            sawExpOrEdu = true
          }
          if (noiseM) {
            cutAt = Math.min(cutAt, noiseM.index)
          }
          if (!extractedArea && cutAt > 0) {
            const prefix = token.slice(0, cutAt).replace(/[\s·•・|/,:：]+$/, '').trim()
            if (prefix && !isNonAreaToken(prefix)) {
              extractedArea = prefix
            }
          }
          continue
        }
        if (!extractedArea && !sawExpOrEdu && token.length <= 32) {
          extractedArea = token
        }
      }
      cleanLoc = extractedArea
    }
  }

  const rawDist = (district || '').replace(/\u00a0/g, ' ').trim()
  const isDirtyDistrict =
    !rawDist ||
    /^[|｜·•・\-/,.:：]+$/.test(rawDist) ||
    /[|｜\r\n]/.test(rawDist) ||
    isNonAreaToken(rawDist) ||
    INLINE_EXP_RE.test(rawDist) ||
    INLINE_EDU_RE.test(rawDist) ||
    INLINE_NOISE_RE.test(rawDist)
  const cleanDist = isDirtyDistrict ? '' : rawDist
  const finalLoc =
    cleanDist && cleanLoc
      ? cleanLoc.includes(cleanDist)
        ? cleanLoc
        : `${cleanLoc} · ${cleanDist}`
      : cleanLoc || cleanDist || emptyFallback

  return {
    location: finalLoc,
    experience: resolvedExp,
    degree: resolvedEdu,
  }
}

export function formatJobLocationDisplay(
  location?: string | null,
  district?: string | null,
  experience?: string | null,
  degree?: string | null,
  emptyFallback = '-'
): string {
  return extractCleanJobMeta(location, district, experience, degree, emptyFallback).location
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
  const cleaned = extractCleanJobMeta(meta?.location, meta?.district, meta?.experience, meta?.degree, '')
  const excluded = new Set<string>()
  const addExcluded = (val?: string | null) => {
    const norm = normalizeMetaToken(val)
    if (norm) excluded.add(norm)
  }
  addExcluded(meta?.experience)
  addExcluded(meta?.degree)
  addExcluded(cleaned.experience)
  addExcluded(cleaned.degree)
  addExcluded(meta?.location)
  addExcluded(meta?.district)
  addExcluded(cleaned.location)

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
