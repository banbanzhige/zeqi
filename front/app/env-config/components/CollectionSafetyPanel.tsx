'use client'

import UnrestrictedPlatformLimitsCard from '@/app/components/UnrestrictedPlatformLimitsCard'
import BrowserConcurrencyCard from './BrowserConcurrencyCard'
import BrowserEngineSettingsCard from './BrowserEngineSettingsCard'

export default function CollectionSafetyPanel() {
  return (
    <div className="space-y-5">
      {/* 1. 多平台同时采集（浏览器并发） */}
      <BrowserConcurrencyCard />

      {/* 2. 外站采集与投递安全上限护栏（紧凑单行条，二次风险确认解锁） */}
      <UnrestrictedPlatformLimitsCard variant="card" />

      {/* 3. 采集浏览器内核兜底切换与网络代理 */}
      <BrowserEngineSettingsCard />
    </div>
  )
}
