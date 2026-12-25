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
  return `${type}:${value.trim().toLowerCase()}`
}
