import { splitTagInput } from './tag-input'

export type BlacklistType = 'company' | 'job' | 'job_content' | 'recruiter'

export type BlacklistItem = {
  id: number
  value: string
  type: BlacklistType
}

export type BlacklistPresetChip = {
  type: BlacklistType
  value: string
  scopeLabel: string
  tip: string
}

export const BLACKLIST_TYPE_SHORT_LABELS: Record<BlacklistType, string> = {
  company: '公司',
  job: '标题',
  job_content: '正文',
  recruiter: '招聘者',
}

export const BLACKLIST_QUICK_SUGGESTIONS: Record<BlacklistType, { hint: string; terms: string[] }> = {
  company: {
    hint: '按公司名称拦截（常见中介/人力参考，点击才加入，出厂默认为空）：',
    terms: ['劳务派遣', '人力资源', '人才服务', '外包'],
  },
  job: {
    hint: '只查岗位标题与标签，不误伤正文背景（点击才加入）：',
    terms: ['电销', '纯销售', '客服', '兼职', '实习'],
  },
  job_content: {
    hint: '连岗位说明正文一起严查，自动跳过“非/无/不”否定句（点击才加入）：',
    terms: ['招转培', '培训贷', '付费培训', '无底薪'],
  },
  recruiter: {
    hint: '同时匹配 HR 姓名和 HR 职位（点击才加入）：',
    terms: ['猎头', '招聘顾问'],
  },
}

/**
 * 新手 5 步向导第 4 步「常用屏蔽词（选填）」快捷参考清单：
 * 出厂全部默认不选中，仅由用户按需点选后批量加入全局黑名单，避免一刀切误伤 HR、兼职、销售等正常岗位。
 */
export const ONBOARDING_BLACKLIST_PRESETS: readonly BlacklistPresetChip[] = [
  { type: 'company', value: '劳务派遣', scopeLabel: '公司', tip: '按公司名称屏蔽含“劳务派遣”的企业' },
  { type: 'company', value: '人力资源', scopeLabel: '公司', tip: '按公司名称屏蔽含“人力资源”的企业（应聘 HR 岗位请勿勾选）' },
  { type: 'company', value: '外包', scopeLabel: '公司', tip: '按公司名称屏蔽含“外包”的企业' },
  { type: 'job', value: '电销', scopeLabel: '标题', tip: '仅查岗位标题与标签，不误伤正文背景' },
  { type: 'job', value: '纯销售', scopeLabel: '标题', tip: '仅查岗位标题与标签，不误伤正文背景' },
  { type: 'job', value: '客服', scopeLabel: '标题', tip: '仅查岗位标题与标签，不误伤正文背景' },
  { type: 'job', value: '兼职', scopeLabel: '标题', tip: '仅查岗位标题与标签，屏蔽兼职岗位' },
  { type: 'job', value: '实习', scopeLabel: '标题', tip: '仅查岗位标题与标签，屏蔽实习岗位（应届找实习请勿勾选）' },
  { type: 'job_content', value: '招转培', scopeLabel: '正文', tip: '连岗位说明正文一起严查（自动跳过“非/无/不”否定句）' },
  { type: 'job_content', value: '培训贷', scopeLabel: '正文', tip: '连岗位说明正文一起严查（自动跳过“非/无/不”否定句）' },
  { type: 'job_content', value: '付费培训', scopeLabel: '正文', tip: '连岗位说明正文一起严查（自动跳过“非/无/不”否定句）' },
  { type: 'job_content', value: '无底薪', scopeLabel: '正文', tip: '连岗位说明正文一起严查（自动跳过“非/无/不”否定句）' },
  { type: 'recruiter', value: '猎头', scopeLabel: '招聘者', tip: '匹配招聘者姓名与职位中的“猎头”' },
]

export function normalizeBlacklistType(raw?: string): BlacklistType {
  const t = (raw || '').trim().toLowerCase()
  if (t === 'job' || t === 'job_content' || t === 'recruiter') return t
  return 'company'
}

export function blacklistEntryKey(type: BlacklistType, value: string): string {
  const clean = value
    .replace(CONTROL_CHARS_REGEX, '')
    .replace(NBSP_CHARS_REGEX, ' ')
    .trim()
  return `${type}:${clean.toLowerCase()}`
}

const PRESERVE_ASCII_COMMA_SPLIT_REGEX = /[，、;；\r\n]+/
const CONTROL_CHARS_REGEX = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F\u200B-\u200D\uFEFF]/g
const NBSP_CHARS_REGEX = /[\u00A0\u2007\u202F]/g

/**
 * 按黑名单类型拆分多词输入并忽略大小写去重（与后端 BossService.splitBlacklistInput 保持一致）：
 * - job / job_content：按中英文逗号、顿号、分号与换行拆分；
 * - company / recruiter：按中文逗号、顿号、分号与换行拆分，保留外企名与英文姓名/头衔中的半角逗号（如 "Apple, Inc."、"Smith, John"）。
 */
export function splitBlacklistInput(type: BlacklistType, raw: string): string[] {
  if (!raw) return []
  const normalizedRaw = raw.replace(CONTROL_CHARS_REGEX, '').replace(NBSP_CHARS_REGEX, ' ')
  const parts =
    type === 'company' || type === 'recruiter'
      ? normalizedRaw
          .split(PRESERVE_ASCII_COMMA_SPLIT_REGEX)
          .map((s) => s.trim())
          .filter(Boolean)
      : splitTagInput(normalizedRaw)
  const seen = new Set<string>()
  const unique: string[] = []
  for (const part of parts) {
    const key = part.toLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    unique.push(part)
  }
  return unique
}

/**
 * 将剪贴板中的多行文本规范化为单行输入可识别的顿号「、」分隔串，
 * 避免从表格/备忘录复制多行黑名单粘贴到单行 <input> 时被浏览器直接吞掉换行导致粘词。
 * 单行粘贴返回 null，保持浏览器默认粘贴行为不变。
 */
export function normalizeMultilineBlacklistPaste(pastedText: string): string | null {
  if (!pastedText || !/[\r\n]/.test(pastedText)) return null
  const lines = pastedText
    .replace(CONTROL_CHARS_REGEX, '')
    .replace(NBSP_CHARS_REGEX, ' ')
    .split(/\r?\n+/)
    .map((line) => line.trim().replace(/[，、;；]+$/g, '').trim())
    .filter(Boolean)
  return lines.join('、')
}

export function applyMultilineBlacklistPaste(
  currentValue: string,
  pastedText: string,
  selectionStart: number | null,
  selectionEnd: number | null
): string | null {
  const normalized = normalizeMultilineBlacklistPaste(pastedText)
  if (normalized === null) return null
  const start = selectionStart ?? currentValue.length
  const end = selectionEnd ?? currentValue.length
  const before = currentValue.slice(0, start)
  const after = currentValue.slice(end)
  const needPrefixSep = before.trim().length > 0 && !/[,，、;；]\s*$/.test(before) && normalized.length > 0
  const needSuffixSep = after.trim().length > 0 && !/^\s*[,，、;；]/.test(after) && normalized.length > 0
  return `${before}${needPrefixSep ? '、' : ''}${normalized}${needSuffixSep ? '、' : ''}${after}`
}
