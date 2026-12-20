'use client'

import { useMemo } from 'react'
import { Briefcase, Radar, ShieldCheck } from 'lucide-react'
import SpotlightTour, { type SpotlightStep, useSpotlightTourOnce } from '@/app/components/SpotlightTour'

/** 商业四平台（Boss / 智联 / 猎聘 / 51job）共享同一个已读标记，全站只弹出 1 次 */
export const COMMERCIAL_PLATFORM_TOUR_KEY = 'zeqi:tour:commercial-workbench:v1'

interface Props {
  /** 是否允许自动触发（建议在非「平台配置」视图且首屏就绪时为 true） */
  enabled: boolean
  platformName: string
  isLoggedInOrSaved: boolean
  onOpenConfig: () => void
}

/**
 * 商业四平台首次进入的 3 步局部聚光灯指引：
 * 1. 左上角身份与纯采集模式 -> 消除“会不会乱群投”的顾虑；
 * 2. 求职方向胶囊条 -> 说明多方向独立打分与切换；
 * 3. 右上角采集/登录主按钮 -> 说明首次深度建库、日常增量快扫与定时监控。
 */
export default function CommercialPlatformTour({
  enabled,
  platformName,
  isLoggedInOrSaved,
  onOpenConfig,
}: Props) {
  const { open, dismiss } = useSpotlightTourOnce(COMMERCIAL_PLATFORM_TOUR_KEY, enabled, 260)

  const steps = useMemo<SpotlightStep[]>(
    () => [
      {
        key: 'identity',
        anchor: 'platform-identity',
        badge: '纯采集保护',
        icon: <ShieldCheck className="h-3.5 w-3.5" />,
        title: '默认纯采集，绝不私自群投',
        description: `登录后会自动同步你在 ${platformName} 上已设的求职期望，顶栏同步展示当前定位与状态；所有投递均由你确认后才执行。`,
        cutoutTitle: '点击进入下一步',
      },
      {
        key: 'directions',
        anchor: 'platform-directions',
        badge: '多方向隔离',
        icon: <Briefcase className="h-3.5 w-3.5" />,
        title: '按求职方向独立打分与分流',
        description:
          '支持同时推进多个求职方向，点胶囊即可切换独立大盘与推荐清单，各用各的绑定简历与偏好权重、互不串味。',
        paddingX: 6,
        paddingY: 4,
        cutoutTitle: '点击进入下一步',
      },
      {
        key: 'fetch',
        anchor: 'platform-fetch',
        badge: isLoggedInOrSaved ? '采集节奏' : '扫码登录',
        icon: <Radar className="h-3.5 w-3.5" />,
        title: isLoggedInOrSaved
          ? '首次深度建库，日常增量快扫'
          : '先扫码登录，再开启深度建库 / 快扫',
        description: isLoggedInOrSaved
          ? '点按钮右侧小箭头可切换「深度建库」与「增量快扫」；熟悉后可在「平台配置」开启低频定时，自动追新岗。'
          : '点这里打开择栖专用采集窗口扫码登录，凭据仅保存在本地；该窗口专用于登录与采集，日常看岗与聊天请用手机 APP 或自己的浏览器。',
        primaryLabel: '我知道了',
        secondaryLink: {
          label: '去平台配置',
          onClick: () => {
            dismiss()
            onOpenConfig()
          },
        },
        onPrimaryClick: dismiss,
        onCutoutClick: dismiss,
        cutoutTitle: '点击完成引导',
      },
    ],
    [platformName, isLoggedInOrSaved, dismiss, onOpenConfig]
  )

  return <SpotlightTour open={open} steps={steps} onClose={dismiss} />
}
