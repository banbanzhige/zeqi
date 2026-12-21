'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import Link from 'next/link'
import { ArrowUpRight, ChevronDown, Globe, MapPin, Search, X } from 'lucide-react'
import { Label } from '@/components/ui/label'
import { API_BASE } from '@/lib/api'
import {
  TAG_DELIMITER_TEST,
  TAG_TRAILING_DELIMITER_TEST,
  mergeTagsCaseInsensitive,
  splitTagInput,
} from '@/lib/tag-input'
import { isImeSafeEnter } from '@/lib/utils'

const OVERSEAS_SEARCH_KEYWORDS = [
  '海外', '国外', '出国', '驻外', '出海', '外派', '境外',
  '新加坡', '迪拜', '阿联酋', '沙特', '中东', '东南亚', '欧洲', '北美', '非洲', '拉美', '澳洲',
  '美国', '英国', '日本', '东京', '大阪', '韩国', '首尔', '德国', '法国', '加拿大', '澳大利亚', '新西兰',
  '马来西亚', '吉隆坡', '泰国', '曼谷', '越南', '胡志明', '河内', '印尼', '雅加达', '菲律宾', '墨西哥', '巴西',
  'overseas', 'abroad', 'singapore', 'dubai', 'japan', 'usa', 'uk', 'europe', 'australia', 'canada',
]

const GUANGXI_LEVEL1_CITIES = [
  '南宁', '桂林', '柳州', '河池', '贵港', '百色', '梧州', '北海',
  '防城港', '钦州', '贺州', '来宾', '崇左', '玉林', '凭祥',
] as const

const GUANGXI_CITY_DISTRICTS: Record<string, readonly string[]> = {
  南宁: ['青秀区', '兴宁区', '江南区', '西乡塘区', '良庆区', '邕宁区', '武鸣区', '横州市', '隆安县', '马山县', '上林县', '宾阳县'],
}

function normalizeCityBaseName(city: string): string {
  return (city || '').trim().replace(/市$/, '')
}

function mergeGuangxiCities(base: string[]): string[] {
  const seen = new Set(base.map(normalizeCityBaseName))
  const merged = [...base]
  for (const gxCity of GUANGXI_LEVEL1_CITIES) {
    if (!seen.has(gxCity)) {
      seen.add(gxCity)
      merged.push(gxCity)
    }
  }
  return merged
}

function mergeGuangxiDistricts(city: string, base: string[]): string[] {
  const key = normalizeCityBaseName(city)
  const extra = GUANGXI_CITY_DISTRICTS[key]
  if (!extra) return base
  const seen = new Set(base)
  const merged = [...base]
  for (const d of extra) {
    if (!seen.has(d)) {
      seen.add(d)
      merged.push(d)
    }
  }
  return merged
}

function isOverseasSearchQuery(raw: string): boolean {
  const q = (raw || '').trim().toLowerCase()
  if (!q) return false
  return OVERSEAS_SEARCH_KEYWORDS.some((kw) => q.includes(kw))
}

/**
 * 拉取后端城市字典与指定城市的行政区/热门商圈候选（含已抓岗位提取的真实商圈）。
 * 适用于新手向导、求职意向页及其他任何需要选城市+商圈的表单。
 */
export function useCityDistrictOptions(city: string) {
  const [cities, setCities] = useState<string[]>([])
  const [districtsByCity, setDistrictsByCity] = useState<{ city: string; options: string[] } | null>(null)
  const [loading, setLoading] = useState(false)
  const seqRef = useRef(0)

  useEffect(() => {
    const seq = ++seqRef.current
    const trimmed = (city || '').trim()
    const timer = window.setTimeout(async () => {
      setLoading(true)
      try {
        const qs = trimmed ? `?city=${encodeURIComponent(trimmed)}` : ''
        const res = await fetch(`${API_BASE}/api/scoring/location-options${qs}`, { cache: 'no-store' })
        const data = await res.json().catch(() => ({}))
        if (seq !== seqRef.current) return
        if (data.success) {
          if (Array.isArray(data.cities) && data.cities.length > 0) {
            setCities(mergeGuangxiCities(data.cities))
          } else {
            setCities((prev) => (prev.length > 0 ? prev : [...GUANGXI_LEVEL1_CITIES]))
          }
          const rawDistricts = Array.isArray(data.districts) ? data.districts : []
          setDistrictsByCity({ city: trimmed, options: mergeGuangxiDistricts(trimmed, rawDistricts) })
        }
      } catch {
        // 忽略网络抖动，允许手输
        setCities((prev) => (prev.length > 0 ? prev : [...GUANGXI_LEVEL1_CITIES]))
        if (trimmed) {
          setDistrictsByCity((prev) =>
            prev?.city === trimmed ? prev : { city: trimmed, options: mergeGuangxiDistricts(trimmed, []) }
          )
        }
      } finally {
        if (seq === seqRef.current) setLoading(false)
      }
    }, trimmed ? 120 : 0)

    return () => window.clearTimeout(timer)
  }, [city])

  const districts = districtsByCity?.city === city.trim() ? districtsByCity.options : []
  return { cities, districts, loading }
}

type SearchableCitySelectProps = {
  value: string
  cities: string[]
  onChange: (city: string) => void
  label?: string
  placeholder?: string
  required?: boolean
  hasError?: boolean
  size?: 'sm' | 'md'
  autoFocus?: boolean
}

export function SearchableCitySelect({
  value,
  cities,
  onChange,
  label = '常驻 / 目标城市',
  placeholder = '搜索或选择城市...',
  required = false,
  hasError = false,
  size = 'md',
  autoFocus = false,
}: SearchableCitySelectProps) {
  const [open, setOpen] = useState(false)
  const [query, setQuery] = useState(value)
  const boxRef = useRef<HTMLDivElement | null>(null)
  const inputRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    setQuery(value)
  }, [value])

  useEffect(() => {
    if (!autoFocus) return
    const timer = window.setTimeout(() => {
      inputRef.current?.focus()
      inputRef.current?.select()
      setOpen(true)
    }, 20)
    return () => window.clearTimeout(timer)
  }, [autoFocus])

  useEffect(() => {
    const onDocClick = (e: MouseEvent) => {
      if (boxRef.current && !boxRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDocClick)
    return () => document.removeEventListener('mousedown', onDocClick)
  }, [])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return cities.slice(0, 48)
    if (q.includes('广西')) {
      const gxMatched = cities.filter((c) =>
        GUANGXI_LEVEL1_CITIES.includes(normalizeCityBaseName(c) as (typeof GUANGXI_LEVEL1_CITIES)[number])
      )
      const rest = cities.filter((c) => c.toLowerCase().includes(q) && !gxMatched.includes(c))
      return [...gxMatched, ...rest].slice(0, 48)
    }
    return cities.filter((c) => c.toLowerCase().includes(q)).slice(0, 48)
  }, [cities, query])

  const selectCity = (city: string) => {
    setQuery(city)
    onChange(city)
    setOpen(false)
  }

  const isSm = size === 'sm'

  return (
    <div className="space-y-1.5 relative" ref={boxRef}>
      {label && (
        <div className="flex h-5 items-center justify-between gap-2">
          <Label
            className={`${
              isSm ? 'text-[11.5px] font-medium text-foreground/85' : 'text-xs font-semibold text-foreground/90'
            } leading-none`}
          >
            {label}
            {required && <span className="ml-1 text-red-500">*</span>}
          </Label>
        </div>
      )}
      <div className="relative">
        <Search
          className={`pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground ${
            isSm ? 'h-3.5 w-3.5' : 'h-4 w-4 left-3'
          }`}
        />
        <input
          ref={inputRef}
          autoComplete="off"
          value={query}
          onFocus={() => setOpen(true)}
          onChange={(e) => {
            const v = e.target.value
            setQuery(v)
            onChange(v.trim())
            setOpen(true)
          }}
          onKeyDown={(e) => {
            if (isImeSafeEnter(e) && filtered.length > 0) {
              e.preventDefault()
              selectCity(filtered[0])
            } else if (e.key === 'Escape' && open) {
              e.stopPropagation()
              setOpen(false)
            }
          }}
          placeholder={placeholder}
          className={`w-full border bg-white dark:bg-white/5 outline-none transition-all focus:ring-2 ${
            isSm
              ? 'h-9 rounded-lg pl-8 pr-12 text-xs shadow-xs'
              : 'h-[40px] rounded-xl pl-9 pr-14 text-sm shadow-sm'
          } ${
            hasError
              ? 'border-red-500 ring-2 ring-red-400/25 focus:border-red-500 focus:ring-red-400/30'
              : 'border-slate-300/80 dark:border-white/15 focus:border-teal-500 focus:ring-teal-400/25'
          }`}
        />
        <div className="absolute right-2 top-1/2 -translate-y-1/2 flex items-center gap-0.5">
          {query && (
            <button
              type="button"
              onClick={() => selectCity('')}
              className="p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
              aria-label="清空城市"
            >
              <X className={isSm ? 'h-3.5 w-3.5' : 'h-4 w-4'} />
            </button>
          )}
          <button
            type="button"
            onClick={() => setOpen((v) => !v)}
            className="p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
            aria-label="展开城市列表"
          >
            <ChevronDown className={`${isSm ? 'h-3.5 w-3.5' : 'h-4 w-4'} transition-transform ${open ? 'rotate-180' : ''}`} />
          </button>
        </div>
      </div>

      {open && (
        <div className="absolute z-[60] mt-1 w-full rounded-xl border border-slate-200 dark:border-neutral-700 bg-white dark:bg-neutral-900 shadow-xl p-2 max-h-56 overflow-y-auto">
          {filtered.length === 0 ? (
            <div className="space-y-1.5">
              {isOverseasSearchQuery(query) && (
                <div className="rounded-lg border border-teal-500/25 bg-teal-500/[0.07] px-2.5 py-2 text-[11.5px] leading-relaxed text-teal-900 dark:text-teal-200">
                  <div className="flex items-center gap-1 font-semibold">
                    <Globe className="h-3.5 w-3.5 shrink-0 text-teal-600 dark:text-teal-300" />
                    <span>找海外 / 驻外岗位？</span>
                  </div>
                  <p className="mt-0.5 text-[11px] text-teal-800/90 dark:text-teal-200/85">
                    此处面向国内城市；出海与海外岗位请前往左侧「外聘网」工作台，支持按大洲与国家多选。
                  </p>
                  <Link
                    href="/wpin"
                    onClick={() => setOpen(false)}
                    className="mt-1 inline-flex items-center gap-0.5 font-semibold text-teal-700 dark:text-teal-300 hover:underline"
                  >
                    <span>前往外聘网</span>
                    <ArrowUpRight className="h-3 w-3" />
                  </Link>
                </div>
              )}
              <button
                type="button"
                onClick={() => {
                  if (query.trim()) selectCity(query.trim())
                  else setOpen(false)
                }}
                className="w-full px-2 py-1.5 text-left text-xs text-muted-foreground hover:bg-slate-100 dark:hover:bg-neutral-800 rounded-lg cursor-pointer"
              >
                {query.trim() ? `直接使用城市「${query.trim()}」` : '暂无候选城市，请直接输入'}
              </button>
            </div>
          ) : (
            <div className="grid grid-cols-3 gap-1">
              {filtered.map((c) => {
                const active = value === c
                return (
                  <button
                    key={c}
                    type="button"
                    onClick={() => selectCity(c)}
                    className={`rounded-lg px-2 py-1.5 text-xs text-left truncate transition-colors cursor-pointer ${
                      active
                        ? 'bg-teal-600 text-white font-semibold'
                        : 'hover:bg-slate-100 dark:hover:bg-neutral-800 text-foreground'
                    }`}
                  >
                    {c}
                  </button>
                )
              })}
            </div>
          )}
        </div>
      )}
    </div>
  )
}

type SearchableDistrictSelectProps = {
  city: string
  values: string[]
  districts: string[]
  onChange: (next: string[]) => void
  label?: string
  placeholder?: string
  maxVisibleChips?: number
  size?: 'sm' | 'md'
}

export function SearchableDistrictSelect({
  city,
  values,
  districts,
  onChange,
  label = '意向商圈 / 行政区',
  placeholder,
  maxVisibleChips = 2,
  size = 'md',
}: SearchableDistrictSelectProps) {
  const [draft, setDraft] = useState('')
  const [open, setOpen] = useState(false)
  const containerRef = useRef<HTMLDivElement | null>(null)
  const inputRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    const onDocClick = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDocClick)
    return () => document.removeEventListener('mousedown', onDocClick)
  }, [])

  const filteredOptions = useMemo(() => {
    const q = draft.trim().toLowerCase()
    if (!q) return districts
    return districts.filter((item) => item.toLowerCase().includes(q))
  }, [districts, draft])

  const isSm = size === 'sm'
  const isNationwide = city.trim() === '全国' || city.trim() === '不限'

  const commitRaw = (raw: string) => {
    if (isNationwide) return
    const parts = splitTagInput(raw)
    if (parts.length === 0) {
      if (raw) setDraft('')
      return
    }
    onChange(mergeTagsCaseInsensitive(values, parts))
    setDraft('')
  }

  const commitDraft = () => commitRaw(draft)

  const toggleItem = (item: string) => {
    if (isNationwide) return
    if (values.includes(item)) {
      onChange(values.filter((v) => v !== item))
    } else {
      onChange([...values, item])
    }
  }

  const visibleValues = values.slice(0, maxVisibleChips)
  const overflowCount = Math.max(0, values.length - maxVisibleChips)
  const effectivePlaceholder =
    placeholder ||
    (isNationwide
      ? '全国不限城市，无需限定商圈'
      : city.trim()
        ? `筛选 ${city.trim()} 行政区/商圈...`
        : '先选城市展开商圈，或直接输入...')

  return (
    <div className="space-y-1.5 relative" ref={containerRef}>
      {label && (
        <div className="flex h-5 items-center justify-between gap-2">
          <Label
            className={`${
              isSm ? 'text-[11.5px] font-medium text-foreground/85' : 'text-xs font-semibold text-foreground/90'
            } leading-none`}
          >
            {label}
          </Label>
          {values.length > 0 && (
            <button
              type="button"
              onClick={() => onChange([])}
              className="text-[11px] leading-none text-muted-foreground hover:text-rose-500 transition-colors shrink-0 cursor-pointer"
            >
              清空 ({values.length})
            </button>
          )}
        </div>
      )}

      <div
        onClick={() => {
          if (isNationwide) return
          inputRef.current?.focus()
          setOpen(true)
        }}
        className={`w-full flex items-center flex-nowrap overflow-hidden gap-1 border transition-all ${
          isNationwide
            ? 'border-slate-200/80 dark:border-white/10 bg-slate-50 dark:bg-white/[0.03] opacity-70 cursor-not-allowed'
            : 'bg-white dark:bg-white/5 cursor-text focus-within:ring-2 border-slate-300/80 dark:border-white/15 focus-within:border-teal-500 focus-within:ring-teal-400/25'
        } ${
          isSm ? 'h-9 rounded-lg px-2.5 text-xs shadow-xs' : 'h-[40px] rounded-xl px-3 text-sm shadow-sm gap-1.5'
        }`}
      >
        <MapPin className={`text-muted-foreground shrink-0 ${isSm ? 'h-3.5 w-3.5' : 'h-4 w-4'}`} />

        {visibleValues.map((item) => (
          <span
            key={item}
            className={`inline-flex items-center gap-0.5 rounded-full border border-teal-500/35 bg-teal-500/12 text-teal-800 dark:text-teal-200 font-medium shrink-0 ${
              isSm ? 'px-2 py-0 text-[11px] max-w-[92px]' : 'px-2.5 py-0.5 text-xs max-w-[116px]'
            }`}
          >
            <span className="truncate">{item}</span>
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation()
                onChange(values.filter((v) => v !== item))
              }}
              className="rounded-full p-0.5 hover:bg-black/10 dark:hover:bg-white/15 transition-colors shrink-0 cursor-pointer"
              aria-label={`移除 ${item}`}
            >
              <X className="h-2.5 w-2.5" />
            </button>
          </span>
        ))}

        {overflowCount > 0 && (
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation()
              setOpen(true)
            }}
            className="shrink-0 inline-flex items-center rounded-full border border-slate-300 dark:border-white/20 bg-slate-100 dark:bg-white/10 px-1.5 py-0 text-[11px] font-medium text-foreground/80 hover:border-teal-400 transition-colors cursor-pointer"
            title={`还有 ${overflowCount} 个已选商圈，点击查看`}
          >
            +{overflowCount}
          </button>
        )}

        <input
          ref={inputRef}
          autoComplete="off"
          disabled={isNationwide}
          value={isNationwide ? '' : draft}
          onFocus={() => {
            if (!isNationwide) setOpen(true)
          }}
          onPaste={(e) => {
            if (isNationwide) return
            const pasted = e.clipboardData?.getData('text') || ''
            if (!TAG_DELIMITER_TEST.test(pasted)) return
            e.preventDefault()
            const el = e.currentTarget
            const start = el.selectionStart ?? draft.length
            const end = el.selectionEnd ?? draft.length
            commitRaw(`${draft.slice(0, start)}${pasted}${draft.slice(end)}`)
          }}
          onChange={(e) => {
            if (isNationwide) return
            const val = e.target.value
            if (TAG_DELIMITER_TEST.test(val)) {
              if (TAG_TRAILING_DELIMITER_TEST.test(val)) {
                commitRaw(val)
                return
              }
              const lastDelimIdx = Math.max(
                val.lastIndexOf(','),
                val.lastIndexOf('，'),
                val.lastIndexOf('、'),
                val.lastIndexOf(';'),
                val.lastIndexOf('；'),
                val.lastIndexOf('\n'),
                val.lastIndexOf('\r')
              )
              const parts = splitTagInput(val.slice(0, lastDelimIdx))
              if (parts.length > 0) {
                onChange(mergeTagsCaseInsensitive(values, parts))
              }
              setDraft(val.slice(lastDelimIdx + 1))
              setOpen(true)
              return
            }
            setDraft(val)
            setOpen(true)
          }}
          onKeyDown={(e) => {
            if (isNationwide) return
            if (isImeSafeEnter(e)) {
              e.preventDefault()
              commitDraft()
            } else if (e.key === 'Backspace' && draft === '' && values.length > 0) {
              onChange(values.slice(0, -1))
            } else if (e.key === 'Escape' && open) {
              e.stopPropagation()
              setOpen(false)
            }
          }}
          placeholder={isNationwide || values.length === 0 ? effectivePlaceholder : '添加或筛选...'}
          className={`flex-1 min-w-[44px] bg-transparent py-1 outline-none placeholder:text-muted-foreground/65 disabled:cursor-not-allowed ${
            isSm ? 'text-xs' : 'text-sm'
          }`}
        />

        {!isNationwide && (
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation()
              setOpen((v) => !v)
            }}
            className="ml-auto shrink-0 text-muted-foreground hover:text-foreground p-0.5 cursor-pointer"
            aria-label="展开商圈候选"
          >
            <ChevronDown className={`${isSm ? 'h-3.5 w-3.5' : 'h-4 w-4'} transition-transform ${open ? 'rotate-180' : ''}`} />
          </button>
        )}
      </div>

      {open && !isNationwide && (
        <div className="absolute z-[60] mt-1 w-full rounded-xl border border-slate-200 dark:border-neutral-700 bg-white dark:bg-neutral-900 shadow-xl p-2.5 max-h-56 overflow-y-auto space-y-2">
          {overflowCount > 0 && (
            <div className="pb-2 border-b border-slate-100 dark:border-neutral-800 space-y-1">
              <div className="text-[11px] text-muted-foreground">已选（{values.length} 项）：</div>
              <div className="flex flex-wrap gap-1.5">
                {values.map((item) => (
                  <span
                    key={`sel-${item}`}
                    className="inline-flex items-center gap-1 rounded-full border border-teal-500/35 bg-teal-500/12 text-teal-800 dark:text-teal-200 px-2 py-0.5 text-[11px] font-medium"
                  >
                    <span>{item}</span>
                    <button
                      type="button"
                      onClick={() => onChange(values.filter((v) => v !== item))}
                      className="rounded-full p-0.5 hover:bg-black/10 dark:hover:bg-white/15 cursor-pointer"
                      aria-label={`移除 ${item}`}
                    >
                      <X className="h-2.5 w-2.5" />
                    </button>
                  </span>
                ))}
              </div>
            </div>
          )}

          <div>
            <div className="text-[11px] text-muted-foreground mb-1.5">
              {isNationwide
                ? '已选择「全国」不限城市，国内岗位均不作跨城扣分；如需聚焦特定城市商圈，请先改选具体城市。'
                : city.trim()
                  ? `${city.trim()} 常见行政区 / 商圈（可多选或回车自定义）：`
                  : '先选择城市即可加载商圈候选：'}
            </div>
            {filteredOptions.length === 0 ? (
              <div className="px-1 py-1 text-xs text-muted-foreground">
                {draft.trim() ? (
                  <button
                    type="button"
                    onClick={commitDraft}
                    className="text-teal-700 dark:text-teal-300 font-medium hover:underline cursor-pointer"
                  >
                    + 点击或按回车添加「{draft.trim()}」
                  </button>
                ) : isNationwide ? (
                  '全国模式下保持留空即可'
                ) : (
                  '暂无预置商圈，直接输入区名或商圈名回车即可添加'
                )}
              </div>
            ) : (
              <div className="flex flex-wrap gap-1.5">
                {filteredOptions.map((opt) => {
                  const active = values.includes(opt)
                  return (
                    <button
                      key={opt}
                      type="button"
                      onClick={() => toggleItem(opt)}
                      className={`rounded-full px-2.5 py-1 text-xs border transition-colors cursor-pointer ${
                        active
                          ? 'border-teal-600 bg-teal-600 text-white font-medium'
                          : 'border-slate-200 dark:border-neutral-700 hover:border-teal-400 text-foreground'
                      }`}
                    >
                      {active ? '✓ ' : '+ '}
                      {opt}
                    </button>
                  )
                })}
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}
