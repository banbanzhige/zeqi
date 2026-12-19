'use client'

import { useMemo, useState } from 'react'
import { AlertTriangle, Check, MapPin, Search, Trash2, X } from 'lucide-react'
import { Input } from '@/components/ui/input'

export interface GxrcDistrictOption {
  code: string
  name: string
}

export interface GxrcCityOption {
  code: string
  name: string
  districts?: GxrcDistrictOption[]
}

export const ALL_GUANGXI_OPTION: GxrcDistrictOption = {
  code: '1',
  name: '全广西',
}

export const DEFAULT_GXRC_CITY_OPTIONS: GxrcCityOption[] = [
  {
    code: '2',
    name: '南宁市',
    districts: [
      { code: '230', name: '青秀区' },
      { code: '233', name: '兴宁区' },
      { code: '232', name: '江南区' },
      { code: '231', name: '西乡塘区' },
      { code: '234', name: '良庆区' },
      { code: '59', name: '邕宁区' },
      { code: '61', name: '武鸣区' },
      { code: '66', name: '横州市' },
      { code: '62', name: '隆安县' },
      { code: '63', name: '马山县' },
      { code: '64', name: '上林县' },
      { code: '65', name: '宾阳县' },
    ],
  },
  { code: '3', name: '桂林市', districts: [] },
  { code: '4', name: '柳州市', districts: [] },
  { code: '10', name: '河池市', districts: [] },
  { code: '12', name: '贵港市', districts: [] },
  { code: '13', name: '百色市', districts: [] },
  { code: '69', name: '梧州市', districts: [] },
  { code: '70', name: '北海市', districts: [] },
  { code: '71', name: '防城港市', districts: [] },
  { code: '72', name: '钦州市', districts: [] },
  { code: '74', name: '贺州市', districts: [] },
  { code: '75', name: '来宾市', districts: [] },
  { code: '77', name: '崇左市', districts: [] },
  { code: '78', name: '玉林市', districts: [] },
  { code: '150', name: '凭祥市', districts: [] },
]

export function mergeGxrcCityOptions(remote?: GxrcCityOption[] | null): GxrcCityOption[] {
  if (!Array.isArray(remote) || remote.length === 0) return DEFAULT_GXRC_CITY_OPTIONS
  const defaultByCode = new Map(DEFAULT_GXRC_CITY_OPTIONS.map((c) => [c.code, c]))
  const seen = new Set<string>()
  const merged: GxrcCityOption[] = []

  for (const item of remote) {
    const code = String(item?.code ?? '').trim()
    const name = String(item?.name ?? '').trim()
    if (!code || !name || code === ALL_GUANGXI_OPTION.code || seen.has(code)) continue
    seen.add(code)
    const fallback = defaultByCode.get(code)
    const remoteDistricts = Array.isArray(item.districts)
      ? item.districts
          .map((d) => ({ code: String(d?.code ?? '').trim(), name: String(d?.name ?? '').trim() }))
          .filter((d) => d.code && d.name)
      : []
    merged.push({
      code,
      name,
      districts: remoteDistricts.length > 0 ? remoteDistricts : fallback?.districts ?? [],
    })
  }

  for (const def of DEFAULT_GXRC_CITY_OPTIONS) {
    if (!seen.has(def.code)) {
      merged.push(def)
    }
  }
  return merged
}

export function resolveGxrcLocationLabels(
  targetCities: string[],
  targetDistricts: string[],
  cityOptions: GxrcCityOption[],
  allGuangxiOption: GxrcDistrictOption = ALL_GUANGXI_OPTION
): string[] {
  const cityNameByCode = new Map<string, string>()
  const districtLabelByCode = new Map<string, string>()

  for (const c of cityOptions) {
    cityNameByCode.set(c.code, c.name)
    for (const d of c.districts || []) {
      districtLabelByCode.set(d.code, `${c.name}·${d.name}`)
    }
  }

  const out: string[] = []
  const seen = new Set<string>()
  const pushUnique = (label: string) => {
    if (label && !seen.has(label)) {
      seen.add(label)
      out.push(label)
    }
  }

  for (const raw of targetCities || []) {
    const code = String(raw).trim()
    if (!code) continue
    if (code === allGuangxiOption.code) {
      pushUnique(allGuangxiOption.name)
    } else {
      pushUnique(cityNameByCode.get(code) || code)
    }
  }
  for (const raw of targetDistricts || []) {
    const code = String(raw).trim()
    if (!code) continue
    pushUnique(districtLabelByCode.get(code) || code)
  }
  return out
}

interface GxrcRegionPickerProps {
  refreshing: boolean
  onRefresh: (city: GxrcCityOption) => void
  cityOptions: GxrcCityOption[]
  allGuangxiOption?: GxrcDistrictOption
  selectedCities: string[]
  selectedDistricts: string[]
  onChange: (next: { targetCities: string[]; targetDistricts: string[] }) => void
}

export default function GxrcRegionPicker({
  refreshing,
  onRefresh,
  cityOptions,
  allGuangxiOption = ALL_GUANGXI_OPTION,
  selectedCities,
  selectedDistricts,
  onChange,
}: GxrcRegionPickerProps) {
  const citiesWithDistricts = useMemo(
    () => cityOptions.filter((c) => Array.isArray(c.districts) && c.districts.length > 0),
    [cityOptions]
  )
  const [focusedDistrictCityCode, setFocusedDistrictCityCode] = useState<string>(
    () => citiesWithDistricts[0]?.code || '2'
  )
  const [searchQuery, setSearchQuery] = useState('')

  const allGxCode = allGuangxiOption.code
  const isAllGuangxi = selectedCities.includes(allGxCode)
  const selectedCitySet = useMemo(() => new Set(selectedCities), [selectedCities])
  const selectedDistrictSet = useMemo(() => new Set(selectedDistricts), [selectedDistricts])

  const focusedDistrictCity = useMemo(
    () =>
      citiesWithDistricts.find((c) => c.code === focusedDistrictCityCode) ??
      citiesWithDistricts[0] ??
      null,
    [citiesWithDistricts, focusedDistrictCityCode]
  )

  const districtOwnerMap = useMemo(() => {
    const map = new Map<string, { cityCode: string; cityName: string; districtName: string }>()
    for (const c of cityOptions) {
      for (const d of c.districts || []) {
        map.set(d.code, { cityCode: c.code, cityName: c.name, districtName: d.name })
      }
    }
    return map
  }, [cityOptions])

  const cityNameByCode = useMemo(() => {
    const map = new Map<string, string>()
    for (const c of cityOptions) map.set(c.code, c.name)
    return map
  }, [cityOptions])

  const toggleAllGuangxi = () => {
    if (isAllGuangxi) {
      onChange({ targetCities: [], targetDistricts: [] })
    } else {
      onChange({ targetCities: [allGxCode], targetDistricts: [] })
    }
  }

  const toggleCityWhole = (city: GxrcCityOption) => {
    if (city.districts && city.districts.length > 0) {
      setFocusedDistrictCityCode(city.code)
    }
    const cityDistrictCodes = new Set((city.districts || []).map((d) => d.code))
    const baseCities = selectedCities.filter((c) => c !== allGxCode)
    if (baseCities.includes(city.code)) {
      onChange({
        targetCities: baseCities.filter((c) => c !== city.code),
        targetDistricts: selectedDistricts,
      })
    } else {
      onChange({
        targetCities: [...baseCities, city.code],
        // 选中整城时清理该城下细分区县，避免同一城市既全城又分区重复搜索
        targetDistricts: selectedDistricts.filter((d) => !cityDistrictCodes.has(d)),
      })
    }
  }

  const toggleDistrict = (cityCode: string, districtCode: string) => {
    const baseCities = selectedCities.filter((c) => c !== allGxCode && c !== cityCode)
    if (selectedDistrictSet.has(districtCode)) {
      onChange({
        targetCities: baseCities,
        targetDistricts: selectedDistricts.filter((d) => d !== districtCode),
      })
    } else {
      onChange({
        targetCities: baseCities,
        targetDistricts: [...selectedDistricts, districtCode],
      })
    }
  }

  const clearAll = () => {
    onChange({ targetCities: [], targetDistricts: [] })
  }

  const countSelectedDistrictsInCity = (city: GxrcCityOption) => {
    let count = 0
    for (const d of city.districts || []) {
      if (selectedDistrictSet.has(d.code)) count++
    }
    return count
  }

  const trimmedQuery = searchQuery.trim().toLowerCase()
  const searchResults = useMemo(() => {
    if (!trimmedQuery) return []
    const hits: Array<
      | { kind: 'all'; code: string; label: string; subLabel: string }
      | { kind: 'city'; city: GxrcCityOption; label: string; subLabel: string }
      | { kind: 'district'; city: GxrcCityOption; district: GxrcDistrictOption; label: string; subLabel: string }
    > = []
    if (allGuangxiOption.name.toLowerCase().includes(trimmedQuery) || trimmedQuery === '广西') {
      hits.push({ kind: 'all', code: allGxCode, label: allGuangxiOption.name, subLabel: '覆盖广西全部城市' })
    }
    for (const c of cityOptions) {
      if (c.name.toLowerCase().includes(trimmedQuery)) {
        hits.push({
          kind: 'city',
          city: c,
          label: c.name,
          subLabel: '全市',
        })
      }
      for (const d of c.districts || []) {
        if (d.name.toLowerCase().includes(trimmedQuery)) {
          hits.push({
            kind: 'district',
            city: c,
            district: d,
            label: d.name,
            subLabel: c.name,
          })
        }
      }
    }
    return hits.slice(0, 24)
  }, [trimmedQuery, cityOptions, allGuangxiOption, allGxCode])

  const totalSelectedCount = selectedCities.length + selectedDistricts.length

  return (
    <div className="space-y-3">
      {/* 已选范围概览条 */}
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border/75 bg-muted/35 px-3.5 py-2.5">
        <div className="flex flex-wrap items-center gap-1.5 min-w-0">
          <span className="text-xs font-medium text-muted-foreground shrink-0">
            已选地区{totalSelectedCount > 0 ? ` (${totalSelectedCount})` : ''}
          </span>
          {totalSelectedCount === 0 ? (
            <span className="inline-flex items-center gap-1 rounded-full border border-amber-500/35 bg-amber-500/10 px-2.5 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-300">
              <AlertTriangle className="h-3 w-3 shrink-0" aria-hidden="true" />
              请至少选择一个城市、区县或「全广西」
            </span>
          ) : (
            <>
              {selectedCities.map((code) => {
                const label = code === allGxCode ? allGuangxiOption.name : cityNameByCode.get(code) || code
                return (
                  <span
                    key={`city-${code}`}
                    className="inline-flex items-center gap-1 rounded-full border border-primary/35 bg-primary/10 pl-2.5 pr-1.5 py-0.5 text-[11px] font-medium text-primary"
                  >
                    <span>{label}</span>
                    <button
                      type="button"
                      onClick={() =>
                        onChange({
                          targetCities: selectedCities.filter((c) => c !== code),
                          targetDistricts: selectedDistricts,
                        })
                      }
                      aria-label={`移除 ${label}`}
                      className="inline-flex h-4 w-4 items-center justify-center rounded-full hover:bg-primary/20 transition-colors cursor-pointer"
                    >
                      <X className="h-2.5 w-2.5" aria-hidden="true" />
                    </button>
                  </span>
                )
              })}
              {selectedDistricts.map((code) => {
                const owner = districtOwnerMap.get(code)
                const label = owner ? `${owner.cityName} · ${owner.districtName}` : code
                return (
                  <span
                    key={`dist-${code}`}
                    className="inline-flex items-center gap-1 rounded-full border border-primary/35 bg-primary/10 pl-2.5 pr-1.5 py-0.5 text-[11px] font-medium text-primary"
                  >
                    <span>{label}</span>
                    <button
                      type="button"
                      onClick={() =>
                        onChange({
                          targetCities: selectedCities,
                          targetDistricts: selectedDistricts.filter((d) => d !== code),
                        })
                      }
                      aria-label={`移除 ${label}`}
                      className="inline-flex h-4 w-4 items-center justify-center rounded-full hover:bg-primary/20 transition-colors cursor-pointer"
                    >
                      <X className="h-2.5 w-2.5" aria-hidden="true" />
                    </button>
                  </span>
                )
              })}
            </>
          )}
        </div>
        {totalSelectedCount > 0 && (
          <button
            type="button"
            onClick={clearAll}
            className="inline-flex items-center gap-1 rounded-lg px-2 py-1 text-[11px] text-muted-foreground hover:text-rose-600 hover:bg-rose-500/10 transition-colors shrink-0 cursor-pointer"
          >
            <Trash2 className="h-3 w-3" aria-hidden="true" />
            清空
          </button>
        )}
      </div>

      {/* 全广西开关 + 快捷搜索 */}
      <div className="flex flex-wrap items-center justify-between gap-2.5">
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            aria-pressed={isAllGuangxi}
            onClick={toggleAllGuangxi}
            className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer ${
              isAllGuangxi
                ? 'border-primary bg-primary text-primary-foreground shadow-2xs'
                : 'border-border/80 bg-card hover:border-primary/45 hover:bg-primary/[0.04] text-foreground'
            }`}
          >
            {isAllGuangxi ? (
              <Check className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
            ) : (
              <MapPin className="h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
            )}
            <span>{allGuangxiOption.name}</span>
          </button>
          <span className="text-[11px] text-muted-foreground">
            {isAllGuangxi ? '已覆盖广西全部城市，点具体城市可切换为单城筛选' : '或直接点选下方城市（支持多选）'}
          </span>
        </div>

        <div className="relative w-full sm:w-60">
          <Search
            className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground"
            aria-hidden="true"
          />
          <Input
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="搜索城市或区县（如青秀、桂林）"
            aria-label="搜索广西城市或区县"
            className="h-8 pl-8 pr-7 text-xs"
          />
          {searchQuery && (
            <button
              type="button"
              onClick={() => setSearchQuery('')}
              aria-label="清除搜索"
              className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
            >
              <X className="h-3.5 w-3.5" aria-hidden="true" />
            </button>
          )}
        </div>
      </div>

      {/* 搜索结果 或 宽松芯片城市列表 + 内联区县细选 */}
      {trimmedQuery ? (
        <div className="rounded-xl border border-border/80 bg-muted/20 p-3">
          {searchResults.length === 0 ? (
            <div className="py-4 text-center text-xs text-muted-foreground">
              未找到「{searchQuery.trim()}」，当前仅支持广西区内城市与区县
            </div>
          ) : (
            <div className="flex flex-wrap gap-2">
              {searchResults.map((hit) => {
                const active =
                  hit.kind === 'all'
                    ? isAllGuangxi
                    : hit.kind === 'city'
                    ? selectedCitySet.has(hit.city.code)
                    : selectedDistrictSet.has(hit.district.code)
                const key =
                  hit.kind === 'all'
                    ? 'all-gx'
                    : hit.kind === 'city'
                    ? `c-${hit.city.code}`
                    : `d-${hit.district.code}`
                return (
                  <button
                    key={key}
                    type="button"
                    aria-pressed={active}
                    onClick={() => {
                      if (hit.kind === 'all') toggleAllGuangxi()
                      else if (hit.kind === 'city') toggleCityWhole(hit.city)
                      else toggleDistrict(hit.city.code, hit.district.code)
                    }}
                    className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs transition-colors cursor-pointer ${
                      active
                        ? 'border-primary bg-primary text-primary-foreground font-medium shadow-2xs'
                        : 'border-border/80 bg-card hover:border-primary/45 text-foreground'
                    }`}
                  >
                    {active && <Check className="h-3 w-3 shrink-0" aria-hidden="true" />}
                    <span>{hit.label}</span>
                    <span
                      className={`text-[10.5px] font-normal ${
                        active ? 'text-primary-foreground/80' : 'text-muted-foreground'
                      }`}
                    >
                      {hit.subLabel}
                    </span>
                  </button>
                )
              })}
            </div>
          )}
        </div>
      ) : (
        <div className="space-y-3">
          {/* 15 个广西城市宽松芯片平铺（免嵌套滚动，一目了然） */}
          <div className="flex flex-wrap gap-2" role="group" aria-label="广西城市列表">
            {cityOptions.map((city) => {
              const wholeSelected = selectedCitySet.has(city.code)
              const districtCount = countSelectedDistrictsInCity(city)
              const partialSelected = !wholeSelected && districtCount > 0
              return (
                <button
                  key={city.code}
                  type="button"
                  aria-pressed={wholeSelected}
                  onClick={() => toggleCityWhole(city)}
                  className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs transition-colors cursor-pointer ${
                    wholeSelected
                      ? 'border-primary bg-primary text-primary-foreground font-medium shadow-2xs'
                      : partialSelected
                      ? 'border-primary/50 bg-primary/10 text-primary font-medium'
                      : 'border-border/80 bg-card hover:border-primary/45 hover:bg-primary/[0.04] text-foreground/90'
                  }`}
                >
                  {wholeSelected && <Check className="h-3 w-3 shrink-0" aria-hidden="true" />}
                  <span>{city.name}</span>
                  {partialSelected && (
                    <span className="rounded-full bg-primary/15 px-1.5 py-0.2 text-[10px] font-semibold tabular-nums">
                      {districtCount}区
                    </span>
                  )}
                </button>
              )
            })}
          </div>

          {/* 带区县城市的紧凑内联细选条（如南宁市） */}
          {focusedDistrictCity && focusedDistrictCity.districts && focusedDistrictCity.districts.length > 0 && (
            <div className="rounded-xl border border-border/75 bg-muted/25 px-3.5 py-3 space-y-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="inline-flex items-center gap-1.5 text-xs font-medium text-foreground">
                    <MapPin className="h-3.5 w-3.5 text-primary shrink-0" aria-hidden="true" />
                    <span>{focusedDistrictCity.name}区县细选</span>
                  </span>
                  <button type="button" disabled={refreshing} onClick={() => onRefresh(focusedDistrictCity)}
                    className="text-xs text-primary hover:underline disabled:opacity-50">
                    {refreshing ? '正在更新…' : '更新区县'}
                  </button>
                  {citiesWithDistricts.length > 1 && (
                    <div className="inline-flex flex-wrap items-center gap-1">
                      {citiesWithDistricts.map((c) => (
                        <button
                          key={c.code}
                          type="button"
                          onClick={() => setFocusedDistrictCityCode(c.code)}
                          className={`rounded-md px-2 py-0.5 text-[11px] transition-colors cursor-pointer ${
                            c.code === focusedDistrictCity.code
                              ? 'bg-primary/12 text-primary font-medium'
                              : 'text-muted-foreground hover:text-foreground'
                          }`}
                        >
                          {c.name}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
                <span className="text-[11px] text-muted-foreground">
                  选「整个{focusedDistrictCity.name}」覆盖全市，勾选具体区县可精准定位
                </span>
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                <button
                  type="button"
                  aria-pressed={selectedCitySet.has(focusedDistrictCity.code)}
                  onClick={() => toggleCityWhole(focusedDistrictCity)}
                  className={`inline-flex items-center gap-1 rounded-full border px-3 py-1 text-xs transition-colors cursor-pointer ${
                    selectedCitySet.has(focusedDistrictCity.code)
                      ? 'border-primary bg-primary text-primary-foreground font-medium shadow-2xs'
                      : 'border-border/80 bg-card hover:border-primary/45 text-foreground/90'
                  }`}
                >
                  {selectedCitySet.has(focusedDistrictCity.code) && (
                    <Check className="h-3 w-3 shrink-0" aria-hidden="true" />
                  )}
                  <span>整个{focusedDistrictCity.name}（不限区县）</span>
                </button>

                <span className="h-4 w-px bg-border/80 mx-0.5 hidden sm:inline-block" aria-hidden="true" />

                {focusedDistrictCity.districts.map((dist) => {
                  const checked = selectedDistrictSet.has(dist.code)
                  return (
                    <button
                      key={dist.code}
                      type="button"
                      aria-pressed={checked}
                      onClick={() => toggleDistrict(focusedDistrictCity.code, dist.code)}
                      className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-xs transition-colors cursor-pointer ${
                        checked
                          ? 'border-primary bg-primary/12 text-primary font-medium'
                          : 'border-border/75 bg-card hover:border-primary/45 text-foreground/85'
                      }`}
                    >
                      {checked && <Check className="h-3 w-3 shrink-0" aria-hidden="true" />}
                      <span>{dist.name}</span>
                    </button>
                  )
                })}
              </div>
            </div>
          )}
        </div>
      )}

      <p className="text-[11px] text-muted-foreground leading-relaxed">
        至少选择 1 个城市、区县或「全广西」后才会发起搜索；若已绑定求职方向，也会按广西区内城市自动匹配。
      </p>
    </div>
  )
}
