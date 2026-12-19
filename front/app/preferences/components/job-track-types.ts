export type TrackColorKey = 'celadon' | 'indigo' | 'amber' | 'plum' | 'slate'

export type TrackSyncedExpectation = {
  platform: string
  expectId: string
  expectLabel?: string | null
  positionName?: string | null
  cityName?: string | null
  salaryDesc?: string | null
  enabled: boolean
  removedOnPlatform: boolean
}

export type JobTrack = {
  id: number
  name: string
  colorTag: string
  enabled: boolean
  isDefault: boolean
  baselineOnly?: boolean
  priority: number
  quotaWeight: number
  resumeId?: number | null
  resumeTitle?: string | null
  resumeHasImage?: boolean
  profileId?: number | null
  platforms: string[]
  searchKeywords: string[]
  sayHiOverride?: string | null
  autoGreet?: boolean
  lastRunAt?: string | null
  createdAt?: string | null
  updatedAt?: string | null
  matchedJobCount: number
  sGradeCount: number
  aGradeCount: number
  expectedSalaryMinK?: number | null
  expectedSalaryMaxK?: number | null
  homeCity?: string | null
  presetMode?: string | null
  syncedExpectations?: TrackSyncedExpectation[]
}

export type TrackScoreSummary = {
  trackId: number
  trackName: string
  colorTag: string
  preScore?: number | null
  preGrade?: string | null
  vetoTriggered?: boolean
  aiScore?: number | null
  aiGrade?: string | null
  matchedByCollection?: boolean
}

export type IndustryTrackPreset = {
  code: string
  name: string
  description: string
  crowdTag: string
  scoringPresetMode: string
  suggestedRoles: string[]
  coreSkills: string[]
  bonusSkills: string[]
  excludeKeywords: string[]
  targetLevels: string[]
}

export type TrackColorStyle = {
  key: TrackColorKey
  label: string
  dot: string
  badge: string
  activePill: string
  border: string
}

export const TRACK_COLORS: Record<TrackColorKey, TrackColorStyle> = {
  celadon: {
    key: 'celadon',
    label: '天青',
    dot: 'bg-teal-600 dark:bg-teal-400',
    badge: 'bg-teal-500/12 text-teal-800 dark:text-teal-200 border-teal-500/30',
    activePill: 'border-teal-600 bg-teal-600 text-white shadow-sm',
    border: 'border-teal-500/40',
  },
  indigo: {
    key: 'indigo',
    label: '靛蓝',
    dot: 'bg-indigo-600 dark:bg-indigo-400',
    badge: 'bg-indigo-500/12 text-indigo-800 dark:text-indigo-200 border-indigo-500/30',
    activePill: 'border-indigo-600 bg-indigo-600 text-white shadow-sm',
    border: 'border-indigo-500/40',
  },
  amber: {
    key: 'amber',
    label: '琥珀',
    dot: 'bg-amber-500 dark:bg-amber-400',
    badge: 'bg-amber-500/12 text-amber-800 dark:text-amber-200 border-amber-500/30',
    activePill: 'border-amber-500 bg-amber-500 text-white shadow-sm',
    border: 'border-amber-500/40',
  },
  plum: {
    key: 'plum',
    label: '绛紫',
    dot: 'bg-fuchsia-600 dark:bg-fuchsia-400',
    badge: 'bg-fuchsia-500/12 text-fuchsia-800 dark:text-fuchsia-200 border-fuchsia-500/30',
    activePill: 'border-fuchsia-600 bg-fuchsia-600 text-white shadow-sm',
    border: 'border-fuchsia-500/40',
  },
  slate: {
    key: 'slate',
    label: '墨灰',
    dot: 'bg-slate-600 dark:bg-slate-400',
    badge: 'bg-slate-500/12 text-slate-700 dark:text-slate-200 border-slate-400/35',
    activePill: 'border-slate-700 bg-slate-700 text-white shadow-sm',
    border: 'border-slate-500/40',
  },
}

export const TRACK_COLOR_LIST: TrackColorStyle[] = [
  TRACK_COLORS.celadon,
  TRACK_COLORS.indigo,
  TRACK_COLORS.amber,
  TRACK_COLORS.plum,
  TRACK_COLORS.slate,
]

export function getTrackColorStyle(colorTag?: string | null): TrackColorStyle {
  if (colorTag && colorTag in TRACK_COLORS) {
    return TRACK_COLORS[colorTag as TrackColorKey]
  }
  return TRACK_COLORS.celadon
}

export const TRACK_PLATFORM_OPTIONS = [
  { code: 'boss', label: 'Boss直聘', short: 'Boss', href: '/boss?tab=config' },
  { code: 'liepin', label: '猎聘', short: '猎聘', href: '/liepin?tab=config' },
  { code: 'job51', label: '51job', short: '51job', href: '/51job?tab=config' },
  { code: 'zhilian', label: '智联招聘', short: '智联', href: '/zhilian?tab=config' },
  { code: 'soe', label: '央国企招聘', short: '央国企', href: '/soe?tab=config' },
  { code: 'wpin', label: '外聘网', short: '外聘', href: '/wpin?tab=config' },
  { code: 'gxrc', label: '广西人才网', short: '广西人才', href: '/gxrc?tab=config' },
] as const

export function normalizePlatformCode(code: string): string {
  const lower = (code || '').trim().toLowerCase()
  if (lower === '51job' || lower === 'job51') return 'job51'
  if (lower === 'gxrc' || lower === 'gxrc.com' || lower === '广西人才' || lower === '广西人才网') return 'gxrc'
  if (lower === 'wpin' || lower === 'wpinjobs' || lower === '外聘' || lower === '外聘网') return 'wpin'
  if (lower === 'soe' || lower === '央国企' || lower === '央国企招聘') return 'soe'
  return lower
}

export function formatPlatformShort(code: string): string {
  const norm = normalizePlatformCode(code)
  const found = TRACK_PLATFORM_OPTIONS.find((p) => p.code === norm)
  return found ? found.short : code
}

export function formatPlatformLabel(code: string): string {
  const norm = normalizePlatformCode(code)
  const found = TRACK_PLATFORM_OPTIONS.find((p) => p.code === norm)
  return found ? found.label : code
}

export function getPlatformConfigHref(code: string): string {
  const norm = normalizePlatformCode(code)
  const found = TRACK_PLATFORM_OPTIONS.find((p) => p.code === norm)
  return found ? found.href : '/boss?tab=config'
}

export type TrackSourceKind = 'platform_synced' | 'platform_removed' | 'keyword_only'

export type TrackSourceSummary = {
  kind: TrackSourceKind
  activeExpectations: TrackSyncedExpectation[]
  removedExpectations: TrackSyncedExpectation[]
  sourcePlatforms: string[]
  /** 胶囊内短标签，例如「Boss自选」或「关键词」 */
  pillTag: string
  /** 详情条完整来源文案，例如「Boss直聘 自选职位」或「纯关键词搜索」 */
  badgeLabel: string
}

export function summarizeTrackSource(
  track?: Pick<JobTrack, 'syncedExpectations'> | null
): TrackSourceSummary {
  const list = Array.isArray(track?.syncedExpectations) ? track.syncedExpectations : []
  const activeExpectations = list.filter((item) => !item.removedOnPlatform)
  const removedExpectations = list.filter((item) => item.removedOnPlatform)

  if (activeExpectations.length > 0) {
    const sourcePlatforms = Array.from(
      new Set(activeExpectations.map((item) => normalizePlatformCode(item.platform)).filter(Boolean))
    )
    const shortNames = sourcePlatforms.map(formatPlatformShort).join('·')
    const fullNames = sourcePlatforms.map(formatPlatformLabel).join(' · ')
    return {
      kind: 'platform_synced',
      activeExpectations,
      removedExpectations,
      sourcePlatforms,
      pillTag: `${shortNames}自选`,
      badgeLabel: `${fullNames} 自选职位`,
    }
  }

  if (removedExpectations.length > 0) {
    const sourcePlatforms = Array.from(
      new Set(removedExpectations.map((item) => normalizePlatformCode(item.platform)).filter(Boolean))
    )
    const fullNames = sourcePlatforms.map(formatPlatformLabel).join(' · ')
    return {
      kind: 'platform_removed',
      activeExpectations,
      removedExpectations,
      sourcePlatforms,
      pillTag: '关键词',
      badgeLabel: `原 ${fullNames} 自选（平台已删 · 按关键词）`,
    }
  }

  return {
    kind: 'keyword_only',
    activeExpectations: [],
    removedExpectations: [],
    sourcePlatforms: [],
    pillTag: '关键词',
    badgeLabel: '纯关键词搜索',
  }
}

export type IndustrySkillGroup = {
  id: string
  label: string
  skills: string[]
  excludes: string[]
}

export const INDUSTRY_SKILL_GROUPS: IndustrySkillGroup[] = [
  {
    id: 'general',
    label: '通用职场',
    skills: [
      '项目管理', '跨部门协作', '数据分析', 'Excel/PPT', 'SQL', 'AI工具提效',
      '用户洞察', '方案撰写', '汇报沟通', '复盘总结', 'SOP搭建', '商业分析',
    ],
    excludes: ['培训贷', '招转培', '电话销售', '无底薪'],
  },
  {
    id: 'product_ops',
    label: '产品 / 运营 / 电商',
    skills: [
      '产品规划', '需求分析', '原型设计', '用户增长', '活动策划', '内容运营',
      '电商运营', '直播投流', '千川/巨量', '私域运营', '转化漏斗', 'A/B测试', 'AI产品',
    ],
    excludes: ['纯电销', '地推', '刷单', '客服坐席', '无责底薪'],
  },
  {
    id: 'tech_ai',
    label: '技术研发 / AI',
    skills: [
      'Java', 'Spring Boot', 'Python', 'Golang', 'TypeScript', 'React', 'Vue',
      '大模型', 'Agent', 'RAG', 'MySQL', 'Redis', 'Kafka', 'Kubernetes', 'Docker', '高并发',
    ],
    excludes: ['人力外派', '纯运维', '传统ERP', '出差'],
  },
  {
    id: 'design_media',
    label: '设计 / 视觉 / 传媒',
    skills: [
      'Figma', 'Photoshop', 'Illustrator', 'UI设计', '交互设计', '品牌视觉',
      '电商详情页', 'AIGC绘图', 'C4D', 'After Effects', '视频剪辑', '编导脚本',
    ],
    excludes: ['无偿试稿', '纯套模板'],
  },
  {
    id: 'marketing_sales',
    label: '市场 / 品牌 / 商务',
    skills: [
      '品牌策划', '市场投放', '小红书/抖音营销', '新媒体矩阵', '大客户销售', 'B端商务',
      '渠道拓展', '解决方案', '商务谈判', '招投标', 'CRM管理', '公关传播',
    ],
    excludes: ['纯电销', '保险代理', '网销话术', '地推发单', '无底薪'],
  },
  {
    id: 'finance_hr',
    label: '财务 / 金融 / 人力行政',
    skills: [
      '财务分析', '总账会计', '预算管理', '税务筹划', '审计风控', 'SAP/用友/金蝶',
      'HRBP', '招聘配置', '薪酬绩效', '员工关系', '劳动法合规', '行政统筹',
    ],
    excludes: ['代理记账销售', '电话邀约'],
  },
]
