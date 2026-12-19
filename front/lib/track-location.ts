import type { JobTrack } from '@/app/preferences/components/job-track-types'
import type { SyncedDirectionMeta } from '@/app/components/TrackFilterBar'

/**
 * 解析单个求职方向在指定平台下的定位城市：
 * 优先取该平台已同步的求职期望城市，其次回退到该方向的常驻城市（homeCity）。
 */
export function resolveTrackCity(
  track: JobTrack,
  platform?: string,
  syncedMeta?: SyncedDirectionMeta
): string {
  const metaCity = syncedMeta?.cityName?.trim()
  if (metaCity) return metaCity
  if (platform) {
    const matched = (track.syncedExpectations || []).find(
      (e) =>
        e.enabled &&
        !e.removedOnPlatform &&
        (e.platform === platform || (platform === 'job51' && e.platform === '51job')) &&
        Boolean(e.cityName?.trim())
    )
    if (matched?.cityName?.trim()) return matched.cityName.trim()
  }
  return (track.homeCity || '').trim()
}

export interface WorkbenchLocationDisplay {
  /** 顶栏展示文案，如「南宁」「南宁 · 广州」「全国」「未设地点」 */
  label: string
  /** 去重后的生效城市列表 */
  cities: string[]
  /** 悬浮提示详情 */
  tooltip: string
  /** 是否已有明确地点（用于区分主色与弱化色） */
  hasExplicitCity: boolean
}

function formatCitiesCompact(cities: string[], unit = '城'): string {
  if (cities.length === 0) return ''
  if (cities.length <= 2) return cities.join(' · ')
  return `${cities.slice(0, 2).join(' · ')} 等${cities.length}${unit}`
}

function cleanCityList(raw?: string[]): string[] {
  if (!raw || raw.length === 0) return []
  const seen = new Set<string>()
  const out: string[] = []
  for (const item of raw) {
    const trimmed = (item || '').trim()
    // 跳过纯数字编码或“不限”等无效展示词
    if (!trimmed || trimmed === '不限' || /^\d+$/.test(trimmed)) continue
    if (!seen.has(trimmed)) {
      seen.add(trimmed)
      out.push(trimmed)
    }
  }
  return out
}

/**
 * 统一解析五平台工作台顶栏的「当前定位」展示：
 * - 选中具体方向时：优先展示该方向的定位城市，直观反映当前视角聚焦的地域；
 * - 处于「全部方向」时：
 *   - 央国企等免登录公开源（isOpenPublicPlatform）：优先展示本页明确配置的目标城市，未配置则默认继承方向城市，均空时展示「全国」；
 *   - 商业四平台：汇总当前参与采集方向的去重城市，无则回退到平台级城市兜底，均空时展示「未设地点」。
 */
export function resolveWorkbenchLocation(params: {
  platform: string
  boundTracks: JobTrack[]
  selectedTrackId: number | null
  fallbackCities?: string[]
  syncedMetaByTrackId?: Record<number, SyncedDirectionMeta>
  isOpenPublicPlatform?: boolean
  isOverseasPlatform?: boolean
}): WorkbenchLocationDisplay {
  const {
    platform,
    boundTracks,
    selectedTrackId,
    fallbackCities,
    syncedMetaByTrackId,
    isOpenPublicPlatform = false,
    isOverseasPlatform = false,
  } = params

  const explicitPlatformCities = cleanCityList(fallbackCities)

  // 海外/出海平台（如外聘网）严禁继承国内常驻城市，仅展示已选海外大洲/国家或「海外全部地区」
  if (isOverseasPlatform) {
    if (explicitPlatformCities.length > 0) {
      return {
        label: formatCitiesCompact(explicitPlatformCities, '地'),
        cities: explicitPlatformCities,
        tooltip: `当前海外筛选地区：${explicitPlatformCities.join('、')}（点击前往平台配置调整大洲或国家）`,
        hasExplicitCity: true,
      }
    }
    return {
      label: '海外全部地区',
      cities: [],
      tooltip: '未限定目标国家/地区，默认采集全部海外出海岗位（点击前往平台配置筛选）',
      hasExplicitCity: false,
    }
  }
  const visibleTracks = boundTracks.filter((t) => !t.baselineOnly)
  const activeTracks = visibleTracks.filter((t) => t.enabled)
  const effectiveTracks = activeTracks.length > 0 ? activeTracks : visibleTracks

  const selectedTrack =
    selectedTrackId != null
      ? visibleTracks.find((t) => t.id === selectedTrackId) ?? null
      : null

  if (selectedTrack) {
    const city = resolveTrackCity(selectedTrack, platform, syncedMetaByTrackId?.[selectedTrack.id])
    if (city) {
      const extraScope =
        isOpenPublicPlatform && explicitPlatformCities.length > 0
          ? `（本页采集范围：${explicitPlatformCities.join('、')}，点击可调整）`
          : isOpenPublicPlatform
          ? '（默认继承该方向定位，点击可在本页单独指定采集城市）'
          : '（点击前往「求职意向」调整）'
      return {
        label: city,
        cities: [city],
        tooltip: `方向「${selectedTrack.name}」定位：${city}${extraScope}`,
        hasExplicitCity: true,
      }
    }
    if (explicitPlatformCities.length > 0) {
      const compact = formatCitiesCompact(explicitPlatformCities)
      return {
        label: compact,
        cities: explicitPlatformCities,
        tooltip: isOpenPublicPlatform
          ? `央国企当前采集城市：${explicitPlatformCities.join('、')}（点击前往平台配置调整）`
          : `方向「${selectedTrack.name}」暂未单独设城，沿用平台城市：${explicitPlatformCities.join('、')}`,
        hasExplicitCity: true,
      }
    }
    return isOpenPublicPlatform
      ? {
          label: '全国',
          cities: [],
          tooltip: `方向「${selectedTrack.name}」未设城市，央国企默认采集全国公开岗位（点击前往平台配置指定城市）`,
          hasExplicitCity: false,
        }
      : {
          label: '未设地点',
          cities: [],
          tooltip: `方向「${selectedTrack.name}」尚未设置定位城市，点击前往「求职意向」补充`,
          hasExplicitCity: false,
        }
  }

  // 「全部方向」视角
  const trackCityPairs: Array<{ name: string; city: string }> = []
  const distinctTrackCities: string[] = []
  const citySeen = new Set<string>()
  for (const t of effectiveTracks) {
    const c = resolveTrackCity(t, platform, syncedMetaByTrackId?.[t.id])
    if (!c) continue
    trackCityPairs.push({ name: t.name, city: c })
    if (!citySeen.has(c)) {
      citySeen.add(c)
      distinctTrackCities.push(c)
    }
  }

  if (isOpenPublicPlatform) {
    if (explicitPlatformCities.length > 0) {
      return {
        label: formatCitiesCompact(explicitPlatformCities),
        cities: explicitPlatformCities,
        tooltip: `央国企当前采集城市：${explicitPlatformCities.join('、')}（点击前往平台配置调整）`,
        hasExplicitCity: true,
      }
    }
    if (distinctTrackCities.length > 0) {
      const detail = trackCityPairs.map((p) => `${p.name}（${p.city}）`).join('、')
      return {
        label: formatCitiesCompact(distinctTrackCities),
        cities: distinctTrackCities,
        tooltip: `默认继承求职方向定位：${detail}（点击前往平台配置可单独指定央国企城市）`,
        hasExplicitCity: true,
      }
    }
    return {
      label: '全国',
      cities: [],
      tooltip: '未限定目标城市，默认采集全国央国企公开岗位（点击前往平台配置选择城市）',
      hasExplicitCity: false,
    }
  }

  if (distinctTrackCities.length > 0) {
    const detail = trackCityPairs.map((p) => `${p.name}（${p.city}）`).join('、')
    return {
      label: formatCitiesCompact(distinctTrackCities),
      cities: distinctTrackCities,
      tooltip: `当前方向定位：${detail} · 点击前往「求职意向」调整`,
      hasExplicitCity: true,
    }
  }

  if (explicitPlatformCities.length > 0) {
    return {
      label: formatCitiesCompact(explicitPlatformCities),
      cities: explicitPlatformCities,
      tooltip: `平台默认城市：${explicitPlatformCities.join('、')} · 点击前往「求职意向」按方向精细设置`,
      hasExplicitCity: true,
    }
  }

  return {
    label: '未设地点',
    cities: [],
    tooltip:
      platform === 'gxrc' && visibleTracks.length === 0
        ? '尚未设置广西目标城市，点击前往「平台配置」选择或同步平台求职意向'
        : '尚未设置求职定位城市，点击前往「求职意向」配置',
    hasExplicitCity: false,
  }
}
