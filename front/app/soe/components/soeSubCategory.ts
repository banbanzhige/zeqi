/**
 * 央国企岗位「二级细分」本地规则表。
 *
 * 与后端 SoeCategoryCatalog 同口径：只看岗位名、零 Token、可复现。
 * 先判 A/B/C/D 品类，再在品类内按关键词落细分；都不中时落该品类的「其他」，
 * 保证每个岗位有且只有一个细分，筛选不漏岗、计数不重复。
 */

export type SoeSubRule = { key: string; label: string; pattern: RegExp }

const R = (re: string) => new RegExp(re, 'i')

/** 一级品类判定（顺序即优先级，与后端一致） */
const CATEGORY_RULES: Array<[string, RegExp]> = [
  ['C', R('技术传播|技术营销|技术支持|解决方案|售后|售前')],
  ['C', R('销售|营销|商务|客户经理|客户代表|业务|渠道|理赔|银保|市场')],
  ['D', R('项目管理|项目安全|项目调度|项目专员')],
  ['B', R('电气|电作动|硬件|机械|机电|焊接|数控|装配|操作工|设备|工艺|质检|检验|生产|制造|安全|监理|造价|土建|施工|工程管理')],
  ['A', R('嵌入式|软件|算法|仿真|科研|研发|数据|AI|人工智能|视觉|芯片|自动驾驶')],
  ['D', R('项目|运营|新媒体|内容|编辑|策划|行政|人事|HR|财务|会计|审计|法务|合同|教师|教育|主讲|教练|助理|调度|管培|储备')],
]

/** 二级细分规则（品类内部按顺序命中） */
export const SUB_RULES: Record<string, SoeSubRule[]> = {
  A: [
    { key: 'A4', label: 'AI 与算法', pattern: R('AI|人工智能|算法|机器学习|大模型|视觉|智能') },
    { key: 'A1', label: '软件研发', pattern: R('软件|开发工程师|后端|前端|Java|Python|测试|运维|大数据|数据|云|系统|信息化|程序员') },
    { key: 'A2', label: '嵌入式与硬件', pattern: R('嵌入式|单片机|FPGA|硬件|电路|电子|芯片') },
    { key: 'A3', label: '仿真与结构', pattern: R('仿真|有限元|结构|力学|建模|CAE') },
    { key: 'A5', label: '科研与技术研究', pattern: R('科研|研究|实验|技术中心') },
  ],
  B: [
    { key: 'B6', label: '生产与安全管理', pattern: R('生产管理|安全管理|安全|生产计划|调度|管理岗') },
    { key: 'B1', label: '电气与自动化', pattern: R('电气|自动化|电控|仪表|变电|电工|电作动') },
    { key: 'B4', label: '质量与检验', pattern: R('质量|质检|检验|无损|检测|可靠性|计量') },
    { key: 'B5', label: '工程与施工', pattern: R('土建|造价|监理|施工|测量|安装|建筑|预算|基础设施') },
    { key: 'B2', label: '机械与结构', pattern: R('机械|液压|模具|结构|设计|制图|机电') },
    { key: 'B3', label: '工艺与制造', pattern: R('工艺|制造|焊|装配|加工|数控|操作|车间|锻|铸造|涂装|设备') },
  ],
  C: [
    { key: 'C4', label: '售前售后与支持', pattern: R('售前|售后|支持|解决方案|服务工程师|技术传播|技术营销') },
    { key: 'C5', label: '理赔与保险业务', pattern: R('理赔|车险|非车|银保|保险|人伤') },
    { key: 'C2', label: '商务与采购', pattern: R('商务|采购|招投标|合同|贸易|交易') },
    { key: 'C3', label: '市场与营销', pattern: R('市场|营销|品牌|推广|活动|传播|开发') },
    { key: 'C1', label: '销售与客户', pattern: R('销售|客户经理|客户代表|业务员|大客户|渠道|业务') },
  ],
  D: [
    { key: 'D2', label: '财务与会计', pattern: R('财务|会计|出纳|审计|税务|资金') },
    { key: 'D4', label: '法务与合规', pattern: R('法务|合规|风控|法律|纪检') },
    { key: 'D7', label: '医疗护理', pattern: R('护士|护理|临床|医师|药师|医学') },
    { key: 'D6', label: '教育培训', pattern: R('教师|讲师|班主任|教练|素养|教研|主讲|助教|规划师|促学|阅读') },
    { key: 'D5', label: '运营与电商', pattern: R('运营|电商|新媒体|主播|直播|客服|门店|内容|编辑|编剧|策划') },
    { key: 'D1', label: '项目管理', pattern: R('项目|调度|计划|总监') },
    { key: 'D3', label: '人力与行政', pattern: R('人事|人力|HR|行政|前台|助理|文员|综合岗|主办|管培|储备') },
  ],
}

const OTHER_LABEL: Record<string, string> = {
  A: '其他技术岗',
  B: '其他硬件机电',
  C: '其他销售商务',
  D: '其他职能岗',
}

const LABEL_BY_KEY: Record<string, string> = (() => {
  const map: Record<string, string> = {}
  for (const [cat, rules] of Object.entries(SUB_RULES)) {
    for (const r of rules) map[r.key] = r.label
    map[`${cat}9`] = OTHER_LABEL[cat]
  }
  return map
})()

/** 展示顺序下标（越小的越靠前），用于细分胶囊排序 */
const ORDER_BY_KEY: Record<string, number> = (() => {
  const map: Record<string, number> = {}
  let i = 0
  for (const rules of Object.values(SUB_RULES)) {
    for (const r of rules) map[r.key] = i++
    map[`${rules[0]?.key?.charAt(0) ?? ''}9`] = i++
  }
  return map
})()

export function soeCategoryOf(jobName?: string): string {
  const name = (jobName || '').trim()
  if (!name) return 'D'
  for (const [cat, pattern] of CATEGORY_RULES) {
    if (pattern.test(name)) return cat
  }
  return 'D'
}

/** 岗位 → 细分 key；招聘公告返回空串（不计入任何细分） */
export function soeSubOf(jobName?: string): string {
  const name = (jobName || '').trim()
  if (!name) return ''
  const cat = soeCategoryOf(name)
  for (const rule of SUB_RULES[cat] || []) {
    if (rule.pattern.test(name)) return rule.key
  }
  return `${cat}9`
}

export function soeSubLabel(key: string): string {
  return LABEL_BY_KEY[key] || key
}

export function soeSubOrder(key: string): number {
  const n = ORDER_BY_KEY[key]
  return n == null ? 999 : n
}

export type SoeSubCount = { key: string; label: string; count: number }

/** 按当前清单统计各细分岗位数（口径与「全部细分」一致，互不污染） */
export function buildSoeSubCounts(items: Array<{ jobName?: string }>): SoeSubCount[] {
  const map = new Map<string, number>()
  for (const it of items) {
    const key = soeSubOf(it?.jobName)
    if (!key) continue
    map.set(key, (map.get(key) || 0) + 1)
  }
  return Array.from(map.entries())
    .map(([key, count]) => ({ key, label: soeSubLabel(key), count }))
    .sort((a, b) => soeSubOrder(a.key) - soeSubOrder(b.key) || b.count - a.count)
}