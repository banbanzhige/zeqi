'use client'

import { useState, useEffect, useLayoutEffect, useMemo, useRef } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import {
  BiSave,
  BiKey,
  BiCodeAlt,
  BiCog,
  BiMap,
  BiSearchAlt,
  BiBrain,
  BiChevronDown,
  BiCheck,
  BiBuilding,
  BiSlider,
  BiPalette,
  BiBookOpen,
  BiInfoCircle,
} from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { FloatingTabBar, FloatingTopBar, floatingTabButtonClass } from '@/app/components/FloatingTopBar'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { AiAdvisorPromptSettingsCard } from '@/app/boss/analysis/AiAdvisorPromptSettings'
import AiAdvisorPolicyCard from './components/AiAdvisorPolicyCard'
import UnrestrictedPlatformLimitsCard from '@/app/components/UnrestrictedPlatformLimitsCard'
import GlobalBlacklistPanel from './components/GlobalBlacklistPanel'
import SkillCatalogPanel from './components/SkillCatalogPanel'
import AppearancePrivacyPanel from './components/AppearancePrivacyPanel'
import AboutPanel from './components/AboutPanel'
import { API_BASE } from '@/lib/api'
import { gatewayOrigin, needsGatewayKeyConfirmation, resolveDraftKeySourceOrigin } from '@/lib/llm-gateway'

type EnvTab = 'ai' | 'ai-policy' | 'rules' | 'appearance' | 'about'
type RulesSubTab = 'skills' | 'blacklist'

const initialEnvConfig = {
  hookUrl: '',
  baseUrl: '',
  apiKey: '',
  model: '',
  aiProxy: '',
  aiReasoningEffort: 'auto',
  botIsSend: 0,
  amapWebKey: '',
}

function envPayload(config: typeof initialEnvConfig) {
  return {
    HOOK_URL: config.hookUrl,
    BASE_URL: config.baseUrl.trim(),
    API_KEY: config.apiKey.trim(),
    MODEL: config.model.trim(),
    AI_PROXY: config.aiProxy.trim(),
    AI_REASONING_EFFORT: config.aiReasoningEffort || 'auto',
    BOT_IS_SEND: String(config.botIsSend),
    AMAP_WEB_KEY: config.amapWebKey.trim(),
  }
}

function changedValues(saved: Record<string, string> | null, draft: Record<string, string>) {
  return Object.fromEntries(Object.entries(draft).filter(([key, value]) => saved && saved[key] !== value))
}

async function readConfig(path: string) {
  const response = await fetch(API_BASE + path, { cache: 'no-store' })
  if (!response.ok) throw new Error('加载配置失败')
  return response.json()
}

async function saveConfig(path: string, changes: Record<string, string>) {
  const response = await fetch(API_BASE + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(changes),
  })
  const result = await response.json().catch(() => ({}))
  if (!response.ok || !result.success) throw new Error(result.message || '保存配置失败')
}

export default function EnvConfig() {
  const { privacyMode } = usePrivacy()
  const [activeTab, setActiveTab] = useState<EnvTab>('ai')
  const [rulesSubTab, setRulesSubTab] = useState<RulesSubTab>('skills')
  const [scrollToAmap, setScrollToAmap] = useState(false)

  const [envConfig, setEnvConfig] = useState(initialEnvConfig)
  const [savedEnv, setSavedEnv] = useState<Record<string, string> | null>(null)
  const [webSearchConfig, setWebSearchConfig] = useState({ provider: 'NONE', hasLegacyKey: false })
  const [keySourceOrigin, setKeySourceOrigin] = useState<string | null>(null)
  const [confirmedKeyOrigin, setConfirmedKeyOrigin] = useState<string | null>(null)
  const connectionEditVersion = useRef(0)

  // 原「AI配置」页内容：自动打招呼 AI 开关（boss_config.enable_ai）+ 技能介绍 + 提示词模板（ai 表）
  const [aiGreetingConfig, setAiGreetingConfig] = useState({
    introduce: '',
    prompt: '',
  })
  const [savedGreeting, setSavedGreeting] = useState<Record<string, string> | null>(null)
  const [bossConfigLoaded, setBossConfigLoaded] = useState(false)
  const [enableAutoAiGreeting, setEnableAutoAiGreeting] = useState<number>(0)
  const [togglingEnableAi, setTogglingEnableAi] = useState(false)
  const [blacklistCount, setBlacklistCount] = useState<number | null>(null)
  const [skillCatalogCount, setSkillCatalogCount] = useState<number | null>(null)
  const [skillInitialDiscover, setSkillInitialDiscover] = useState(false)
  const [skillInitialPlatform, setSkillInitialPlatform] = useState<string>('all')
  const [skillInitialTrackId, setSkillInitialTrackId] = useState<number | null>(null)

  const [showApiKey, setShowApiKey] = useState(false)
  const [showAmapKey, setShowAmapKey] = useState(false)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [testingBot, setTestingBot] = useState(false)
  const [testingAi, setTestingAi] = useState(false)
  const [fetchingModels, setFetchingModels] = useState(false)
  const modelRequest = useRef(0)
  const [availableModels, setAvailableModels] = useState<Array<{ id: string; ownedBy?: string }>>([])
  const [modelDropdownOpen, setModelDropdownOpen] = useState(false)
  const [modelMenuPos, setModelMenuPos] = useState<{ top: number; left: number; width: number } | null>(null)
  const [modelFetchNotice, setModelFetchNotice] = useState<{ success: boolean; text: string } | null>(null)
  const [testingAmap, setTestingAmap] = useState(false)
  const [testingSearch, setTestingSearch] = useState(false)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  const [saveResult, setSaveResult] = useState<{ success: boolean; title?: string; message: string } | null>(null)

  // 自动打招呼模板试跑预览状态
  const [sampleJobs, setSampleJobs] = useState<Array<{ id: number; companyName?: string; jobName?: string; salary?: string }>>([])
  const [selectedSampleJobId, setSelectedSampleJobId] = useState<string>('')
  const [previewingGreeting, setPreviewingGreeting] = useState(false)
  const [dryRunningGreeting, setDryRunningGreeting] = useState(false)
  const [greetingTestResult, setGreetingTestResult] = useState<{
    success: boolean
    mode?: string
    message: string
    sampleSource?: string
    placeholderCount?: number
    templateWarning?: string | null
    maskedCount?: number
    renderedPrompt?: string
    generatedGreeting?: string
    wouldSkipJob?: boolean
    modelUsed?: string
    elapsedMs?: number
    reasoningEffortApplied?: string | null
  } | null>(null)
  const [showRenderedPrompt, setShowRenderedPrompt] = useState(false)

  const modelComboRef = useRef<HTMLDivElement | null>(null)
  const modelDropdownPortalRef = useRef<HTMLDivElement | null>(null)

  // 读取 URL ?tab= 参数（兼容从 /ai-config、市场行情、地图与旧链接跳转）
  useEffect(() => {
    if (typeof window === 'undefined') return
    const params = new URLSearchParams(window.location.search)
    const t = params.get('tab')
    if (t === 'services' || t === 'notify' || t === 'map') {
      setActiveTab('ai')
      setScrollToAmap(true)
    } else if (t === 'ai-policy' || t === 'policy' || t === 'prompts') {
      setActiveTab('ai-policy')
    } else if (t === 'blacklist') {
      setActiveTab('rules')
      setRulesSubTab('blacklist')
    } else if (t === 'skills' || t === 'catalog' || t === 'skill-catalog' || t === 'rules') {
      setActiveTab('rules')
      setRulesSubTab('skills')
      if (params.get('discover') === '1' || params.get('discover') === 'true') {
        setSkillInitialDiscover(true)
      }
      const pf = params.get('platform')
      if (pf) setSkillInitialPlatform(pf)
      const tid = Number(params.get('trackId') || '')
      if (Number.isFinite(tid) && tid > 0) setSkillInitialTrackId(tid)
    } else if (t === 'appearance' || t === 'privacy' || t === 'system') {
      setActiveTab('appearance')
    } else if (t === 'about') {
      setActiveTab('about')
    } else if (t === 'ai') {
      setActiveTab('ai')
    }
  }, [])

  useEffect(() => {
    if (!scrollToAmap || activeTab !== 'ai') return
    const timer = window.setTimeout(() => {
      document.getElementById('amap-key-card')?.scrollIntoView({ behavior: 'smooth', block: 'center' })
      setScrollToAmap(false)
    }, 120)
    return () => window.clearTimeout(timer)
  }, [scrollToAmap, activeTab])

  // 计算 Portal 悬浮位置，彻底避免被相邻毛玻璃/动画 Card 的层叠上下文遮挡
  const updateModelDropdownPos = () => {
    const inputBox = modelComboRef.current?.querySelector('[data-model-input-wrap]') as HTMLElement | null
    const rect = (inputBox || modelComboRef.current)?.getBoundingClientRect()
    if (!rect) return
    setModelMenuPos({
      top: rect.bottom + 6,
      left: rect.left,
      width: rect.width,
    })
  }

  // 点击外部、按 Esc 自动收起；滚动或窗口缩放时实时同步 Portal 坐标（useLayoutEffect 确保首帧不闪烁/不飞出）
  useLayoutEffect(() => {
    if (!modelDropdownOpen) {
      setModelMenuPos(null)
      return
    }
    updateModelDropdownPos()
    const handleMouseDown = (e: MouseEvent) => {
      const target = e.target as Node
      if (
        !modelComboRef.current?.contains(target) &&
        !modelDropdownPortalRef.current?.contains(target)
      ) {
        setModelDropdownOpen(false)
      }
    }
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setModelDropdownOpen(false)
    }
    const handleReposition = () => updateModelDropdownPos()
    document.addEventListener('mousedown', handleMouseDown)
    document.addEventListener('keydown', handleKeyDown)
    window.addEventListener('scroll', handleReposition, true)
    window.addEventListener('resize', handleReposition)
    return () => {
      document.removeEventListener('mousedown', handleMouseDown)
      document.removeEventListener('keydown', handleKeyDown)
      window.removeEventListener('scroll', handleReposition, true)
      window.removeEventListener('resize', handleReposition)
    }
  }, [modelDropdownOpen])

  // 并行加载环境变量配置 + 自动打招呼 AI 模板 + enableAi 开关
  const fetchAllConfigs = async () => {
    setLoading(true)
    try {
      const [env, greeting, boss] = await Promise.allSettled([
        savedEnv ? null : readConfig('/api/config'),
        savedGreeting ? null : readConfig('/api/ai/config'),
        bossConfigLoaded ? null : readConfig('/api/boss/config'),
      ])
      if (env.status === 'fulfilled' && env.value?.success && env.value.data) {
        const envJson = env.value
        const loaded = {
          hookUrl: envJson.data.HOOK_URL || '',
          baseUrl: envJson.data.BASE_URL || '',
          apiKey: envJson.data.API_KEY || '',
          model: envJson.data.MODEL || '',
          aiProxy: envJson.data.AI_PROXY || '',
          aiReasoningEffort: (envJson.data.AI_REASONING_EFFORT || 'auto').toLowerCase(),
          botIsSend: (() => {
            const raw = envJson.data.BOT_IS_SEND
            const val = String(raw ?? '').trim().toLowerCase()
            return val === '1' || val === 'true' ? 1 : 0
          })(),
          amapWebKey: envJson.data.AMAP_WEB_KEY || '',
        }
        setEnvConfig(loaded)
        setSavedEnv(envPayload(loaded))
        setKeySourceOrigin(loaded.apiKey.trim() ? gatewayOrigin(loaded.baseUrl) : null)
        setConfirmedKeyOrigin(null)
        setWebSearchConfig({
          provider: String(envJson.data.WEB_SEARCH_PROVIDER || 'NONE').trim().toUpperCase(),
          hasLegacyKey: Boolean(String(envJson.data.WEB_SEARCH_API_KEY ?? '').trim()),
        })
      }

      if (greeting.status === 'fulfilled' && greeting.value?.success && greeting.value.data) {
        const loaded = {
          introduce: greeting.value.data.introduce || '',
          prompt: greeting.value.data.prompt || '',
        }
        setAiGreetingConfig(loaded)
        setSavedGreeting(loaded)
      }

      if (boss.status === 'fulfilled' && boss.value?.config) {
        const raw = boss.value.config.enableAi
        const val = String(raw ?? '').trim().toLowerCase()
        setEnableAutoAiGreeting(val === '1' || val === 'true' || val === 'on' || Number(raw) === 1 ? 1 : 0)
        setBossConfigLoaded(true)
      }
      if (boss.status === 'fulfilled' && Array.isArray(boss.value?.blacklist)) {
        setBlacklistCount(boss.value.blacklist.length)
      }
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    void fetchAllConfigs()
    // 加载前 15 条 Boss 岗位供「打招呼模板试跑」真实选样（失败静默降级为内置示例岗）
    fetch(`${API_BASE}/api/scoring/boss/recommendations?page=1&size=15&sortBy=score`)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (Array.isArray(data?.items) && data.items.length > 0) {
          const list = data.items.map((it: { id: number; companyName?: string; jobName?: string; salary?: string }) => ({
            id: it.id,
            companyName: it.companyName,
            jobName: it.jobName,
            salary: it.salary,
          }))
          setSampleJobs(list)
          setSelectedSampleJobId(String(list[0].id))
        }
      })
      .catch(() => {})
    // 静默拉取行业词库生效词条数供顶栏胶囊展示
    fetch(`${API_BASE}/api/skill-catalog`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (data?.summary?.enabledCount != null) {
          setSkillCatalogCount(Number(data.summary.enabledCount))
        }
      })
      .catch(() => {})
  }, [])

  const envDraft = envPayload(envConfig)
  const envChanges = changedValues(savedEnv, envDraft)
  const greetingChanges = changedValues(savedGreeting, aiGreetingConfig)
  const hasChanges = Object.keys(envChanges).length > 0 || Object.keys(greetingChanges).length > 0
  const draftGatewayOrigin = gatewayOrigin(envDraft.BASE_URL)
  const savedGatewayOrigin = gatewayOrigin(savedEnv?.BASE_URL ?? '')
  const needsKeyConfirmation = needsGatewayKeyConfirmation({
    draftBaseUrl: envDraft.BASE_URL,
    draftApiKey: envDraft.API_KEY,
    savedBaseUrl: savedEnv?.BASE_URL ?? '',
    savedApiKey: savedEnv?.API_KEY ?? '',
    keySourceOrigin,
    confirmedKeyOrigin,
  })
  const canUseGateway = Boolean(draftGatewayOrigin && envDraft.API_KEY) && !needsKeyConfirmation
  const llmConfigured = canUseGateway && Boolean(envDraft.MODEL)

  const handlePreviewGreeting = async (invokeLlm: boolean) => {
    if (invokeLlm && !llmConfigured) return
    if (invokeLlm && draftGatewayOrigin) {
      setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    }
    try {
      if (invokeLlm) {
        setDryRunningGreeting(true)
      } else {
        setPreviewingGreeting(true)
      }
      const res = await fetch(`${API_BASE}/api/ai/greeting/preview`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          prompt: aiGreetingConfig.prompt,
          jobId: selectedSampleJobId ? Number(selectedSampleJobId) : null,
          usePlatformDefault: true,
          invokeLlm,
          ...(invokeLlm ? {
            baseUrl: envDraft.BASE_URL,
            apiKey: envDraft.API_KEY,
            model: envDraft.MODEL,
            aiProxy: envDraft.AI_PROXY,
            reasoningEffort: envDraft.AI_REASONING_EFFORT,
          } : {}),
        }),
      })
      const data = await res.json().catch(() => ({}))
      setGreetingTestResult({
        success: Boolean(data.success),
        mode: data.mode,
        message: data.message || (data.success ? '预览生成成功' : '预览失败'),
        sampleSource: data.sampleSource,
        placeholderCount: data.placeholderCount,
        templateWarning: data.templateWarning ?? null,
        maskedCount: data.maskedCount,
        renderedPrompt: data.renderedPrompt,
        generatedGreeting: data.generatedGreeting,
        wouldSkipJob: Boolean(data.wouldSkipJob),
        modelUsed: data.modelUsed,
        elapsedMs: data.elapsedMs,
        reasoningEffortApplied: data.reasoningEffortApplied ?? null,
      })
      if (!invokeLlm) {
        setShowRenderedPrompt(true)
      }
    } catch {
      setGreetingTestResult({
        success: false,
        message: '请求试跑接口失败，请检查后端服务是否正常运行',
      })
    } finally {
      setPreviewingGreeting(false)
      setDryRunningGreeting(false)
    }
  }

  const filteredModels = useMemo(() => {
    const q = envConfig.model.trim().toLowerCase()
    if (!q) return availableModels
    const matched = availableModels.filter(
      (m) => m.id.toLowerCase().includes(q) || (m.ownedBy || '').toLowerCase().includes(q)
    )
    // 如果输入框已精确等于某个模型名，点击展开时展示全部模型方便切换
    if (matched.length === 1 && matched[0].id.toLowerCase() === q) {
      return availableModels
    }
    return matched
  }, [availableModels, envConfig.model])

  const handleSave = async () => {
    if (loading || saving || !hasChanges || needsKeyConfirmation) return
    const submittedVersion = connectionEditVersion.current
    try {
      setSaving(true)
      const writes: Promise<void>[] = []
      if (Object.keys(envChanges).length) {
        if (envChanges.BASE_URL !== undefined && (!draftGatewayOrigin || draftGatewayOrigin !== savedGatewayOrigin)) {
          envChanges.API_KEY = envDraft.API_KEY
        }
        writes.push(
          saveConfig('/api/config', envChanges).then(() => {
            setSavedEnv(envDraft)
            if (connectionEditVersion.current === submittedVersion) {
              setKeySourceOrigin(envDraft.API_KEY ? draftGatewayOrigin : null)
              setConfirmedKeyOrigin(null)
            }
          })
        )
      }
      if (Object.keys(greetingChanges).length) {
        writes.push(saveConfig('/api/ai/config', greetingChanges).then(() => setSavedGreeting(aiGreetingConfig)))
      }
      const results = await Promise.allSettled(writes)
      const errors = results.filter((result) => result.status === 'rejected')
        .map(({ reason }) => reason instanceof Error ? reason.message : '保存请求失败')
      setSaveResult({
        success: errors.length === 0,
        title: errors.length ? '部分配置保存失败' : '保存成功',
        message: errors.length ? errors.join('。') : '已保存本次修改的配置',
      })
      setShowSaveDialog(true)
    } finally {
      setSaving(false)
    }
  }

  const toggleEnableAutoAiGreeting = async () => {
    if (togglingEnableAi) return
    const next = enableAutoAiGreeting ? 0 : 1
    setEnableAutoAiGreeting(next)
    setTogglingEnableAi(true)
    try {
      const response = await fetch(`${API_BASE}/api/boss/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enableAi: next }),
      })
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`)
      }
    } catch (e) {
      console.error('更新 enableAi 失败:', e)
      setEnableAutoAiGreeting((prev) => (prev ? 0 : 1))
      setSaveResult({
        success: false,
        title: '切换失败',
        message: '切换自动打招呼 AI 开关失败，请检查后端服务连接',
      })
      setShowSaveDialog(true)
    } finally {
      setTogglingEnableAi(false)
    }
  }

  const handleTestBotPush = async () => {
    try {
      setTestingBot(true)
      const response = await fetch(`${API_BASE}/api/config/bot/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ hookUrl: envConfig.hookUrl }),
      })
      const result = await response.json().catch(() => ({}))
      setSaveResult({
        success: Boolean(result.success),
        title: result.success ? '推送测试成功' : '推送测试失败',
        message: result.message || (result.success ? '企业微信测试消息发送成功' : '测试推送失败'),
      })
      setShowSaveDialog(true)
    } catch (error) {
      console.error('测试推送失败:', error)
      setSaveResult({ success: false, title: '推送测试失败', message: '测试推送失败：无法连接后端服务' })
      setShowSaveDialog(true)
    } finally {
      setTestingBot(false)
    }
  }

  const updateModelConnection = (patch: Partial<Pick<typeof initialEnvConfig, 'baseUrl' | 'apiKey' | 'aiProxy'>>) => {
    if (patch.baseUrl !== undefined || patch.apiKey !== undefined) {
      connectionEditVersion.current += 1
      setKeySourceOrigin((source) =>
        resolveDraftKeySourceOrigin(patch.baseUrl ?? envConfig.baseUrl, envConfig.apiKey, patch.apiKey ?? envConfig.apiKey, source)
      )
    }
    modelRequest.current++
    setFetchingModels(false)
    setAvailableModels([])
    setModelDropdownOpen(false)
    setModelFetchNotice(null)
    if (patch.apiKey !== undefined) setConfirmedKeyOrigin(null)
    setEnvConfig((prev) => ({ ...prev, ...patch }))
  }

  const handleFetchModels = async () => {
    if (!canUseGateway) return
    if (draftGatewayOrigin) {
      setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    }
    const request = ++modelRequest.current
    try {
      setFetchingModels(true)
      setModelFetchNotice(null)
      const response = await fetch(`${API_BASE}/api/config/ai/models`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          baseUrl: envConfig.baseUrl.trim(),
          apiKey: envConfig.apiKey.trim(),
          aiProxy: envConfig.aiProxy.trim(),
        }),
      })
      const result = await response.json().catch(() => ({}))
      if (request !== modelRequest.current) return
      if (response.ok && result.success && Array.isArray(result.models)) {
        setAvailableModels(result.models)
        if (result.models[0]?.id) {
          setEnvConfig((prev) => prev.model.trim() ? prev : { ...prev, model: result.models[0].id })
        }
        if (result.models.length > 0) {
          setModelDropdownOpen(true)
        }
        setModelFetchNotice({
          success: true,
          text: result.message || `成功拉取 ${result.models.length} 个模型`,
        })
      } else {
        setModelFetchNotice({
          success: false,
          text: result.message || '获取模型列表失败',
        })
      }
    } catch (error) {
      if (request !== modelRequest.current) return
      console.error('获取模型列表失败:', error)
      setModelFetchNotice({ success: false, text: '获取模型列表失败：无法连接后端服务' })
    } finally {
      if (request === modelRequest.current) setFetchingModels(false)
    }
  }

  const handleTestAiConnection = async () => {
    if (!llmConfigured) return
    if (draftGatewayOrigin) {
      setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    }
    try {
      setTestingAi(true)
      const response = await fetch(`${API_BASE}/api/config/ai/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          baseUrl: envConfig.baseUrl.trim(),
          apiKey: envConfig.apiKey.trim(),
          model: envConfig.model.trim(),
          aiProxy: envConfig.aiProxy.trim(),
          reasoningEffort: envConfig.aiReasoningEffort,
        }),
      })
      const result = await response.json().catch(() => ({}))
      setSaveResult({
        success: Boolean(result.success),
        title: result.success ? 'LLM 连接成功' : 'LLM 连接失败',
        message: result.message || (result.success ? '模型探活成功' : 'LLM 连通性验证失败'),
      })
      setShowSaveDialog(true)
    } catch (error) {
      console.error('测试 LLM 连接失败:', error)
      setSaveResult({ success: false, title: 'LLM 连接失败', message: '测试失败：无法连接后端服务' })
      setShowSaveDialog(true)
    } finally {
      setTestingAi(false)
    }
  }

  const handleTestAmapKey = async () => {
    try {
      setTestingAmap(true)
      const response = await fetch(`${API_BASE}/api/scoring/boss/geo/test-amap`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ key: envConfig.amapWebKey.trim() }),
      })
      const result = await response.json().catch(() => ({}))
      setSaveResult({
        success: Boolean(result.success),
        title: result.success ? '高德 Key 验证通过' : '高德 Key 验证失败',
        message: result.message || (result.success ? '高德 Web 服务 Key 验证通过' : '高德 Key 验证失败'),
      })
      setShowSaveDialog(true)
    } catch (error) {
      console.error('测试高德 Key 失败:', error)
      setSaveResult({ success: false, title: '高德 Key 验证失败', message: '测试失败：无法连接后端服务' })
      setShowSaveDialog(true)
    } finally {
      setTestingAmap(false)
    }
  }

  const handleTestWebSearch = async () => {
    if (!llmConfigured) return
    if (draftGatewayOrigin) {
      setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    }
    try {
      setTestingSearch(true)
      const response = await fetch(`${API_BASE}/api/scoring/search/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          provider: 'LLM_NATIVE',
          baseUrl: envConfig.baseUrl.trim(),
          modelApiKey: envConfig.apiKey.trim(),
          model: envConfig.model.trim(),
          aiProxy: envConfig.aiProxy.trim(),
          reasoningEffort: envConfig.aiReasoningEffort,
        }),
      })
      const result = await response.json().catch(() => ({}))
      setSaveResult({
        success: Boolean(result.success),
        title: result.success ? '模型原生联网连通成功' : '模型原生联网测试失败',
        message: result.message || (result.success ? '模型原生联网搜索测试通过' : '当前模型或网关不支持原生联网搜索'),
      })
      setShowSaveDialog(true)
    } catch (error) {
      console.error('测试模型原生联网失败:', error)
      setSaveResult({ success: false, title: '模型原生联网测试失败', message: '测试失败：无法连接后端服务' })
      setShowSaveDialog(true)
    } finally {
      setTestingSearch(false)
    }
  }

  const setWebSearchProvider = async (provider: 'NONE' | 'LLM_NATIVE') => {
    if (loading || saving || !savedEnv || provider === webSearchConfig.provider) return
    try {
      setSaving(true)
      await saveConfig('/api/config', { WEB_SEARCH_PROVIDER: provider })
      setWebSearchConfig((state) => ({ ...state, provider }))
      setSaveResult({
        success: true,
        title: '联网设置已保存',
        message: provider === 'NONE' ? '已关闭网页搜索' : '已切换到模型原生联网',
      })
    } catch (error) {
      setSaveResult({
        success: false,
        title: '联网设置保存失败',
        message: error instanceof Error ? error.message : '无法连接后端服务',
      })
    } finally {
      setSaving(false)
      setShowSaveDialog(true)
    }
  }

  const nativeWebSearchEnabled = webSearchConfig.provider === 'LLM_NATIVE'
  const legacyWebSearchName = webSearchConfig.provider === 'BOCHA' ? '博查 Bocha'
    : webSearchConfig.provider === 'TAVILY' ? 'Tavily' : null
  const savedModelConfigured = Boolean(savedEnv?.BASE_URL && savedEnv.API_KEY && savedEnv.MODEL)
  const searchConfigured = nativeWebSearchEnabled ? savedModelConfigured : Boolean(legacyWebSearchName && webSearchConfig.hasLegacyKey)
  const searchStatus = !savedEnv ? '未读取配置'
    : legacyWebSearchName ? `${legacyWebSearchName} · ${searchConfigured ? '已启用' : '缺少搜索 Key'}`
    : nativeWebSearchEnabled ? `模型原生 · ${searchConfigured ? '已启用' : '待配置模型'}`
    : '已关闭网页搜索'
  const isInstantSaveTab = activeTab === 'rules' || activeTab === 'appearance' || activeTab === 'about'

  return (
    <div className="space-y-4">
      {/* 二合一无框通透顶栏：左 设置 | 中 居中悬浮四分区胶囊 Tab | 右 保存状态/保存配置 */}
      <FloatingTopBar
        left={
          <>
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
              <BiCog className="text-xl" />
            </div>
            <div className="flex items-center gap-1.5 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                设置
              </h1>
              <InfoTip
                maxWidth={360}
                label="保存与安全脱敏说明"
                content="「模型与服务」中的大模型 API、高德 Key 与打招呼模板修改后点右上角「保存全部配置」持久化（测试按钮直接使用当前输入框内容验证）；「词库与黑名单」、AI 入池策略与「外观与隐私」均为即改即存。所有密钥仅保存在本地 SQLite，简历敏感信息发往大模型前自动脱敏。"
              />
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="设置分区导航">
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'ai'}
              onClick={() => setActiveTab('ai')}
              className={floatingTabButtonClass(activeTab === 'ai', 'teal', true)}
            >
              <BiCodeAlt className="text-[15px] shrink-0" />
              <span>模型与服务</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'ai-policy'}
              onClick={() => {
                setModelDropdownOpen(false)
                setActiveTab('ai-policy')
              }}
              className={floatingTabButtonClass(activeTab === 'ai-policy', 'violet', true)}
            >
              <BiSlider className="text-[15px] shrink-0" />
              <span>AI 策略</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'rules'}
              onClick={() => {
                setModelDropdownOpen(false)
                setActiveTab('rules')
              }}
              className={floatingTabButtonClass(activeTab === 'rules', 'teal', true)}
            >
              <BiBookOpen className="text-[15px] shrink-0" />
              <span>词库与黑名单</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'appearance'}
              onClick={() => {
                setModelDropdownOpen(false)
                setActiveTab('appearance')
              }}
              className={floatingTabButtonClass(activeTab === 'appearance', 'teal', true)}
            >
              <BiPalette className="text-[15px] shrink-0" />
              <span>外观与隐私</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'about'}
              onClick={() => {
                setModelDropdownOpen(false)
                setActiveTab('about')
              }}
              className={floatingTabButtonClass(activeTab === 'about', 'teal', true)}
            >
              <BiInfoCircle className="text-[15px] shrink-0" />
              <span>关于</span>
            </button>
          </FloatingTabBar>
        }
        right={
          isInstantSaveTab && !hasChanges ? (
            activeTab === 'about' ? null : (
              <span className="inline-flex h-8 items-center gap-1.5 rounded-full border border-emerald-500/25 bg-emerald-500/[0.08] px-3 text-[11.5px] font-medium text-emerald-700 dark:text-emerald-300 whitespace-nowrap">
                <BiCheck className="text-sm shrink-0" />
                本页即改即存
              </span>
            )
          ) : (
            <Tooltip content="保存「模型与服务」中的大模型/高德 Key 及「AI 策略」中的打招呼模板修改（词库、黑名单、入池策略与外观切换均即改即存）">
              <Button
                onClick={() => void handleSave()}
                disabled={loading || saving || !hasChanges || needsKeyConfirmation}
                size="sm"
                className="h-9 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-4 text-xs font-medium shadow-sm transition-colors"
              >
                <BiSave className="mr-1.5 text-sm" /> {saving ? '保存中...' : '保存全部配置'}
              </Button>
            </Tooltip>
          )
        }
      />

      {needsKeyConfirmation && (
        <div role="status" className="flex flex-wrap items-center gap-2 rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-sm">
          <span>网关已改为 {draftGatewayOrigin}。可填写新的 API Key，或确认在此地址使用当前 Key。</span>
          <Button type="button" variant="outline" size="sm" onClick={() => setConfirmedKeyOrigin(draftGatewayOrigin)}>
            使用当前 Key
          </Button>
        </div>
      )}

      {loading && (
        <Card className="border-blue-500/20 bg-blue-500/5">
          <CardContent className="pt-6">
            <p className="text-center text-sm text-muted-foreground">加载配置中...</p>
          </CardContent>
        </Card>
      )}
      {!loading && (!savedEnv || !savedGreeting || !bossConfigLoaded) && (
        <div role="alert" className="flex items-center justify-between gap-3 rounded-lg border border-amber-500/30 bg-amber-500/10 p-3 text-sm">
          <span>
            读取失败：{[!savedEnv && '环境配置', !savedGreeting && '招呼语模板', !bossConfigLoaded && 'Boss 开关']
              .filter(Boolean).join('、')}。可以保存其余已加载区块的改动。
          </span>
          <Button type="button" variant="outline" size="sm" disabled={saving} onClick={() => void fetchAllConfigs()}>重试读取</Button>
        </div>
      )}

      {/* ==================== Tab 1：AI 与背调 ==================== */}
      {activeTab === 'ai' && (
        <div className="space-y-5">
          <fieldset disabled={loading || saving || !savedEnv} className="min-w-0 space-y-5">
          {/* 1. 大模型 API 与推理配置 */}
          <Card className="overflow-visible animate-in fade-in slide-in-from-bottom-4 duration-300">
            <CardHeader>
              <div className="flex flex-col gap-2.5 lg:flex-row lg:items-center lg:justify-between">
                <CardTitle className="flex flex-wrap items-center gap-2 min-w-0">
                  <BiCodeAlt className="text-primary shrink-0" />
                  <span className="whitespace-nowrap">大模型 API 与推理配置</span>
                  <span className="hidden xl:inline-flex rounded-full bg-primary/10 text-primary px-2 py-0.5 text-xs font-normal whitespace-nowrap">
                    驱动 AI 打招呼与深度评估
                  </span>
                  <InfoTip
                    maxWidth={340}
                    content="兼容 OpenAI Chat / Responses、DeepSeek、通义千问、OneAPI / NewAPI 与 Ollama 等标准接口。"
                  />
                </CardTitle>
                <div className="flex flex-wrap items-center gap-1.5 xl:gap-2 min-w-0 max-w-full shrink-0">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={fetchingModels || !canUseGateway}
                    onClick={handleFetchModels}
                    className="h-8 px-2.5 text-xs justify-center shrink-0 whitespace-nowrap"
                  >
                    {fetchingModels ? '获取中...' : '获取模型列表'}
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={testingAi || !llmConfigured}
                    onClick={handleTestAiConnection}
                    className="h-8 px-2.5 text-xs justify-center shrink-0 whitespace-nowrap border-violet-500/40 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
                  >
                    {testingAi ? '测试中...' : '测试 LLM 连接'}
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={testingSearch || !llmConfigured}
                    onClick={handleTestWebSearch}
                    className="h-8 px-2.5 text-xs justify-center shrink-0 whitespace-nowrap border-sky-500/40 text-sky-700 dark:text-sky-300 hover:bg-sky-500/10"
                  >
                    {testingSearch ? '测试中...' : '测试原生联网'}
                  </Button>
                </div>
              </div>
            </CardHeader>
            <CardContent className="space-y-4 overflow-visible">
              <div className="whale-api-grid grid grid-cols-1 md:grid-cols-2 gap-4 items-start">
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center gap-1.5">
                    <Label htmlFor="baseUrl">API Base URL</Label>
                    <InfoTip content="本地/局域网地址会自动直连绕过 AI 代理，支持 OpenAI Chat 与 Responses 端点。" />
                  </div>
                  <div className="relative">
                    <img
                      src="/whale-api-peek.webp"
                      alt=""
                      draggable={false}
                      aria-hidden="true"
                      className="whale-only pointer-events-none select-none hidden lg:block absolute right-1 bottom-[calc(100%-6px)] z-10 h-[76px] xl:h-[84px] w-auto object-contain drop-shadow-[0_2px_4px_rgba(30,42,82,0.08)]"
                    />
                    <Input
                      id="baseUrl"
                      type="text"
                      autoComplete="off"
                      spellCheck={false}
                      value={envConfig.baseUrl}
                      onChange={(e) => updateModelConnection({ baseUrl: e.target.value })}
                      placeholder="https://api.openai.com/v1"
                      className="privacy-mask"
                    />
                  </div>
                </div>

                <div className="space-y-1.5">
                  <div className="flex h-5 items-center gap-1.5">
                    <Label htmlFor="apiKey" className="inline-flex items-center gap-1.5">
                      <BiKey className="text-primary" /> API Key
                    </Label>
                    <InfoTip content="填好地址与密钥后，点击右上角「获取模型列表」即可一键拉取并点选可用模型。" />
                  </div>
                  <div className="relative">
                    <Input
                      id="apiKey"
                      type="text"
                      autoComplete="off"
                      spellCheck={false}
                      data-lpignore="true"
                      data-1p-ignore="true"
                      data-form-type="other"
                      value={envConfig.apiKey}
                      onChange={(e) => updateModelConnection({ apiKey: e.target.value })}
                      placeholder="sk-xxxxxxxxxxxxxxxxx"
                      className={`pr-14${showApiKey && !privacyMode ? '' : ' secret-mask'}`}
                    />
                    <Button
                      onClick={() => setShowApiKey(!showApiKey)}
                      disabled={privacyMode}
                      title={privacyMode ? '隐私模式下禁止明文显示密钥' : undefined}
                      variant="ghost"
                      size="sm"
                      className="absolute right-1 top-1/2 -translate-y-1/2 h-7"
                      type="button"
                    >
                      {privacyMode ? '已保护' : showApiKey ? '隐藏' : '显示'}
                    </Button>
                  </div>
                </div>
              </div>

              <div className="grid grid-cols-1 md:grid-cols-3 gap-4 pt-4 border-t border-slate-200/70 dark:border-white/10 items-start">
                {/* 单框可输可点选 Combobox：选完或点外部自动收起，绝不常驻占位 */}
                <div className="space-y-1.5" ref={modelComboRef}>
                  <div className="flex h-5 items-center justify-between gap-2">
                    <div className="inline-flex items-center gap-1.5">
                      <Label htmlFor="model">AI 模型名称</Label>
                      <InfoTip
                        content={
                          availableModels.length > 0
                            ? '输入关键词过滤或点击右侧箭头选模型，选中后自动收起。'
                            : '支持手动输入模型 ID，或点右上角「获取模型列表」自动拉取。'
                        }
                      />
                    </div>
                    {availableModels.length > 0 && (
                      <button
                        type="button"
                        onClick={() => setModelDropdownOpen((v) => !v)}
                        className="text-[11px] font-medium text-emerald-600 dark:text-emerald-400 hover:underline"
                      >
                        已拉取 {availableModels.length} 个{modelDropdownOpen ? '（收起）' : '（展开）'}
                      </button>
                    )}
                  </div>
                  <div className="relative" data-model-input-wrap>
                    <Input
                      id="model"
                      type="text"
                      value={envConfig.model}
                      onFocus={() => {
                        if (availableModels.length > 0) setModelDropdownOpen(true)
                      }}
                      onChange={(e) => {
                        setEnvConfig({ ...envConfig, model: e.target.value })
                        if (availableModels.length > 0) setModelDropdownOpen(true)
                      }}
                      placeholder="如 gpt-5-codex / deepseek-chat"
                      className={availableModels.length > 0 ? 'pr-9' : ''}
                    />
                    {availableModels.length > 0 && (
                      <button
                        type="button"
                        aria-label="展开或收起可用模型列表"
                        onClick={() => setModelDropdownOpen((v) => !v)}
                        className="absolute right-1.5 top-1/2 -translate-y-1/2 inline-flex h-7 w-7 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors"
                      >
                        <BiChevronDown className={`text-lg transition-transform ${modelDropdownOpen ? 'rotate-180' : ''}`} />
                      </button>
                    )}
                  </div>
                </div>

                <div className="space-y-1.5">
                  <div className="flex h-5 items-center gap-1.5">
                    <Label htmlFor="aiReasoningEffort">思考 / 推理强度</Label>
                    <InfoTip content="自动兼容 Chat 与 Responses 推理字段；切到不支持推理强度的普通模型时自动无感降级。" />
                  </div>
                  <Select
                    id="aiReasoningEffort"
                    value={envConfig.aiReasoningEffort}
                    onChange={(e) => setEnvConfig({ ...envConfig, aiReasoningEffort: e.target.value })}
                  >
                    <option value="auto">自动（沿用模型/网关默认）</option>
                    <option value="none">关闭思考 none（最快响应）</option>
                    <option value="low">低强度 low（快速/省额度）</option>
                    <option value="medium">中等强度 medium（均衡 · 推荐）</option>
                    <option value="high">高强度 high（深度评估/背调）</option>
                    <option value="xhigh">极高强度 xhigh（GPT-5 / Codex 深度推理）</option>
                  </Select>
                </div>

                <div className="space-y-1.5">
                  <div className="flex h-5 items-center gap-1.5">
                    <Label htmlFor="aiProxy">AI 请求代理（可选）</Label>
                    <InfoTip content="仅作用于外网大模型请求，不影响 Boss 等招聘网站直连；本地中转或已开 TUN 留空即可。" />
                  </div>
                  <Input
                    id="aiProxy"
                    type="text"
                    value={envConfig.aiProxy}
                    onChange={(e) => updateModelConnection({ aiProxy: e.target.value })}
                    placeholder="http://127.0.0.1:7897（留空直连）"
                  />
                </div>
              </div>

              {/* 模型原生联网背调开关（合并进大模型卡片，0 额外 Key） */}
              <div className="rounded-xl border border-sky-500/20 bg-sky-500/[0.04] px-4 py-2.5 space-y-1.5">
                <div className="flex flex-wrap items-center justify-between gap-3">
                  <div className="flex flex-wrap items-center gap-2 text-xs font-semibold text-foreground min-w-0">
                    <BiSearchAlt className="text-sky-600 dark:text-sky-400 text-sm shrink-0" />
                    <span>联网背调（模型原生）</span>
                    <InfoTip
                      maxWidth={380}
                      content="此处的切换立即保存，无需额外搜索 Key。原生联网已自动适配阿里云百炼（通义千问）、智谱 GLM、火山方舟（豆包）、腾讯混元、百度千帆、OpenRouter 以及支持 Responses 联网的 GPT / Gemini / 兼容中转站；使用 DeepSeek 等纯对话接口时会自动安全退回纯本地深度研判，不影响评分，报告内仍可一键核查社区口碑并补充人工备注。"
                    />
                  </div>
                  <div className="flex flex-wrap items-center gap-2.5">
                    <span
                      role="status"
                      className={`text-xs font-medium ${
                        searchConfigured ? 'text-primary' : 'text-muted-foreground'
                      }`}
                    >
                      {searchStatus}
                    </span>
                    {legacyWebSearchName ? (
                      <>
                        <Button type="button" variant="outline" size="sm" onClick={() => void setWebSearchProvider('LLM_NATIVE')}>
                          切换到模型原生联网
                        </Button>
                        <Button type="button" variant="outline" size="sm" onClick={() => void setWebSearchProvider('NONE')}>
                          关闭联网
                        </Button>
                      </>
                    ) : (
                      <Switch
                        checked={nativeWebSearchEnabled}
                        onCheckedChange={(checked) => void setWebSearchProvider(checked ? 'LLM_NATIVE' : 'NONE')}
                        aria-label="模型原生联网背调开关"
                      />
                    )}
                  </div>
                </div>
                <p className="text-[11px] leading-relaxed text-muted-foreground">
                  已原生适配通义千问（百炼）、智谱 GLM、火山豆包、腾讯混元、百度千帆、OpenRouter 及 Responses 联网网关；DeepSeek 等纯对话接口会自动退回纯本地深度分析，不影响评分，报告里仍可一键跳转知乎 / 小红书 / 脉脉 / 企查查核查并补充人工背调备注。
                </p>
              </div>

              {modelFetchNotice && (
                <div
                  className={`rounded-lg border px-3 py-2 text-xs flex items-center justify-between gap-2 ${
                    modelFetchNotice.success
                      ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                      : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                  }`}
                >
                  <span>{modelFetchNotice.text}</span>
                  <button
                    type="button"
                    onClick={() => setModelFetchNotice(null)}
                    className="opacity-70 hover:opacity-100 shrink-0"
                  >
                    ×
                  </button>
                </div>
              )}
            </CardContent>
          </Card>

          {/* 2. 高德地图 Web 服务 Key（可选，与大模型 API 同属外部服务密钥） */}
          <Card id="amap-key-card" className="animate-in fade-in slide-in-from-bottom-5 duration-300">
            <CardHeader>
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                <CardTitle className="flex flex-wrap items-center gap-2">
                  <BiMap className="text-primary shrink-0" />
                  <span>高德地图 Web 服务 Key</span>
                  <span className="rounded-full bg-muted px-2 py-0.5 text-xs font-normal text-muted-foreground">可选 · 免费额度增强</span>
                  <InfoTip
                    maxWidth={340}
                    content="不填也可使用 0-Key 保底商圈地图；填入免费的「高德 Web 服务 Key」后，可一键将历史写字楼地址精准定位并永久缓存到本地 SQLite。"
                  />
                </CardTitle>
                <a
                  href="https://console.amap.com/dev/key/app"
                  target="_blank"
                  rel="noopener noreferrer"
                  className="text-xs text-primary hover:underline shrink-0"
                >
                  去高德开放平台免费申请 →
                </a>
              </div>
            </CardHeader>
            <CardContent>
              <div className="space-y-1.5">
                <div className="flex h-5 items-center gap-1.5">
                  <Label htmlFor="amapWebKey">AMAP_WEB_KEY</Label>
                  <InfoTip content="请选择高德「Web服务」类型 Key；每条写字楼地址仅查询一次并永久写入本地缓存，重复查看零消耗。" />
                </div>
                <div className="flex flex-col gap-2 sm:flex-row">
                  <div className="relative flex-1">
                    <Input
                      id="amapWebKey"
                      type="text"
                      autoComplete="off"
                      spellCheck={false}
                      data-lpignore="true"
                      data-1p-ignore="true"
                      data-form-type="other"
                      value={envConfig.amapWebKey}
                      onChange={(e) => setEnvConfig({ ...envConfig, amapWebKey: e.target.value })}
                      placeholder="选填：如 a1b2c3d4e5f6...（个人开发者每天免费 5000 次）"
                      className={`pr-14${showAmapKey && !privacyMode ? '' : ' secret-mask'}`}
                    />
                    <Button
                      onClick={() => setShowAmapKey(!showAmapKey)}
                      disabled={privacyMode}
                      title={privacyMode ? '隐私模式下禁止明文显示密钥' : undefined}
                      variant="ghost"
                      size="sm"
                      className="absolute right-1 top-1/2 -translate-y-1/2 h-7"
                      type="button"
                    >
                      {privacyMode ? '已保护' : showAmapKey ? '隐藏' : '显示'}
                    </Button>
                  </div>
                  <Button
                    type="button"
                    variant="outline"
                    disabled={testingAmap || !envConfig.amapWebKey.trim()}
                    onClick={handleTestAmapKey}
                    className="min-w-[96px] justify-center shrink-0"
                  >
                    {testingAmap ? '验证中...' : '测试 Key'}
                  </Button>
                </div>
              </div>
            </CardContent>
          </Card>
          </fieldset>
        </div>
      )}

      {/* ==================== Tab 2：AI 策略与提示词 ==================== */}
      {activeTab === 'ai-policy' && (
        <div className="space-y-5">
          {/* 1. AI 参谋自动入池策略（全平台共享，即改即存） */}
          <AiAdvisorPolicyCard />

          {/* 1.5 外站采集与投递安全上限护栏（全平台共享，高风险二次确认解锁） */}
          <UnrestrictedPlatformLimitsCard variant="card" />

          {/* 2. 自动打招呼 AI 话术模板与试跑 */}
          <fieldset disabled={loading || saving || !savedGreeting} className="min-w-0">
          <Card className="animate-in fade-in slide-in-from-bottom-6 duration-300">
            <CardHeader>
              <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
                <CardTitle className="flex flex-wrap items-center gap-2">
                  <BiBrain className="text-violet-600 dark:text-violet-400 shrink-0" />
                  <span>自动打招呼 AI 话术模板</span>
                  <span className="rounded-full bg-muted px-2 py-0.5 text-xs font-normal text-muted-foreground">
                    自动/批量投递生效
                  </span>
                  <InfoTip
                    maxWidth={340}
                    content="控制 Boss 自动投递或列表直接点「打招呼」时是否实时调 AI 生成招呼语（岗位 AI 深度报告里的定制开场白始终可用，不受此开关影响）。"
                  />
                </CardTitle>
                <div className="flex shrink-0 items-center gap-2.5">
                  <span
                    className={`text-xs font-medium ${
                      enableAutoAiGreeting ? 'text-primary' : 'text-muted-foreground'
                    }`}
                  >
                    {enableAutoAiGreeting ? '自动 AI 打招呼已开启' : '未开启自动 AI 打招呼'}
                  </span>
                  <Switch
                    checked={Boolean(enableAutoAiGreeting)}
                    disabled={togglingEnableAi || !bossConfigLoaded}
                    onCheckedChange={() => void toggleEnableAutoAiGreeting()}
                    aria-label="自动打招呼 AI 开关"
                  />
                </div>
              </div>
            </CardHeader>
            <CardContent className="space-y-5">
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-teal-500/25 bg-teal-500/[0.05] px-3.5 py-2.5 text-xs text-foreground/90 leading-5">
                <span>
                  <strong className="font-semibold text-foreground">这里配置的是「AI 提示词指令模板」</strong>
                  （交给大模型按岗位 JD 动态改写，不是原样发送的固定开场白）。若只想固定发送同一段话术，请关闭右上角开关，并前往维护固定默认底稿：
                </span>
                <Link
                  href="/boss?tab=config&focus=sayHi"
                  className="shrink-0 font-semibold text-teal-700 dark:text-teal-300 hover:underline underline-offset-2"
                >
                  Boss 平台配置 · 默认打招呼语 →
                </Link>
              </div>
              <div className="space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <Label htmlFor="introduce">备用背景介绍</Label>
                  <Link href="/preferences" className="text-xs text-primary hover:underline">
                    与「求职意向」简历自动双向同步，去编辑完整画像 →
                  </Link>
                </div>
                <Textarea
                  id="introduce"
                  value={aiGreetingConfig.introduce}
                  onChange={(e) => setAiGreetingConfig({ ...aiGreetingConfig, introduce: e.target.value })}
                  placeholder="请输入您的核心技能、代表经历与求职优势（外发给 AI 前会自动剥离手机号/邮箱/身份证）..."
                  className="min-h-[120px] resize-y text-sm privacy-mask-strong"
                />
                <p className="text-[11px] text-muted-foreground">试跑与自动打招呼优先读取选用简历的摘要。保存后，这段介绍会在缺少摘要时使用。</p>
              </div>

              <div className="space-y-1.5">
                <div className="flex h-5 items-center gap-1.5">
                  <Label htmlFor="prompt">自动打招呼提示词模板</Label>
                  <InfoTip
                    maxWidth={320}
                    content={
                      <div className="space-y-1">
                        <div className="font-semibold text-white">支持 5 个 %s 动态占位符（按顺序替换）：</div>
                        <div>1. 脱敏个人介绍 · 2. 搜索关键词 · 3. 岗位名称</div>
                        <div>4. 岗位 JD · 5. 默认招呼语</div>
                        <div className="text-slate-300">若 AI 独立回复 false 则仅跳过当前岗位。</div>
                      </div>
                    }
                  />
                </div>
                <Textarea
                  id="prompt"
                  value={aiGreetingConfig.prompt}
                  onChange={(e) => setAiGreetingConfig({ ...aiGreetingConfig, prompt: e.target.value })}
                  placeholder="支持使用 5 个 %s 占位符动态插入内容..."
                  className="min-h-[130px] resize-y text-sm"
                />
              </div>

              {/* 打招呼模板预览与真实岗位试跑区（绝不向 HR 真实发送） */}
              <div className="rounded-xl border border-violet-500/25 bg-violet-500/[0.04] p-3.5 space-y-3">
                <div className="flex flex-col gap-2.5 lg:flex-row lg:items-center lg:justify-between">
                  <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
                    <span>打招呼模板校验与试跑</span>
                    <span className="rounded-full bg-violet-500/12 px-2 py-0.5 text-[10.5px] font-medium text-violet-700 dark:text-violet-300">
                      仅本地预览 · 不发 HR
                    </span>
                    <InfoTip
                      maxWidth={320}
                      content="直接使用上方当前（含未保存）个人介绍、提示词与模型配置模拟真实投递拼装，确认满意后再开启自动打招呼。"
                    />
                  </div>
                  <div className="flex flex-wrap items-center gap-2 min-w-0 max-w-full">
                    <Select
                      aria-label="选择用于试跑的岗位样本"
                      value={selectedSampleJobId}
                      onChange={(e) => setSelectedSampleJobId(e.target.value)}
                      className="w-full sm:w-56 text-xs"
                    >
                      <option value="">内置通用示例岗位（资深产品/运营）</option>
                      {sampleJobs.map((j) => (
                        <option key={j.id} value={String(j.id)}>
                          {(j.companyName || '未知公司') + ' · ' + (j.jobName || '岗位') + (j.salary ? ` (${j.salary})` : '')}
                        </option>
                      ))}
                    </Select>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={previewingGreeting || dryRunningGreeting}
                      onClick={() => handlePreviewGreeting(false)}
                      className="min-w-[116px] justify-center text-xs"
                    >
                      {previewingGreeting ? '拼装中...' : '预览拼装提示词'}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      disabled={previewingGreeting || dryRunningGreeting || !llmConfigured}
                      onClick={() => handlePreviewGreeting(true)}
                      className="min-w-[126px] justify-center text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                    >
                      {dryRunningGreeting ? 'AI 生成中...' : 'AI 试跑生成效果'}
                    </Button>
                  </div>
                </div>

                {greetingTestResult && (
                  <div className="space-y-2.5 pt-2 border-t border-violet-500/20">
                    <div
                      className={`rounded-lg border px-3 py-2 text-xs flex flex-wrap items-center justify-between gap-2 ${
                        !greetingTestResult.success
                          ? 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                          : greetingTestResult.wouldSkipJob || greetingTestResult.templateWarning
                          ? 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                          : 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                      }`}
                    >
                      <span>{greetingTestResult.message}</span>
                      {greetingTestResult.sampleSource && (
                        <span className="text-[11px] opacity-80">{greetingTestResult.sampleSource}</span>
                      )}
                    </div>

                    {greetingTestResult.mode === 'DRY_RUN_LLM' && greetingTestResult.generatedGreeting && (
                      <div
                        className={`rounded-xl border p-3.5 space-y-2 ${
                          greetingTestResult.wouldSkipJob
                            ? 'border-amber-500/35 bg-amber-500/[0.06]'
                            : 'border-teal-500/35 bg-white dark:bg-blacksection'
                        }`}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
                          <span className="font-semibold text-foreground">
                            {greetingTestResult.wouldSkipJob
                              ? 'AI 决策结果：自动跳过该岗位（返回 false）'
                              : 'AI 实际将发给 HR 的开场白预览'}
                          </span>
                          <span className="tabular-nums">
                            {greetingTestResult.generatedGreeting.length} 字
                            {greetingTestResult.modelUsed ? ` · ${greetingTestResult.modelUsed}` : ''}
                            {greetingTestResult.elapsedMs ? ` · ${greetingTestResult.elapsedMs}ms` : ''}
                            {greetingTestResult.reasoningEffortApplied ? ` · 强度 ${greetingTestResult.reasoningEffortApplied}` : ''}
                          </span>
                        </div>
                        <div className="whitespace-pre-wrap text-sm leading-6 text-foreground">
                          {greetingTestResult.generatedGreeting}
                        </div>
                      </div>
                    )}

                    {greetingTestResult.renderedPrompt && (
                      <div className="space-y-1.5">
                        <button
                          type="button"
                          onClick={() => setShowRenderedPrompt((v) => !v)}
                          className="text-xs font-medium text-violet-700 dark:text-violet-300 hover:underline"
                        >
                          {showRenderedPrompt
                            ? `收起完整外发脱敏提示词（已自动脱敏 ${greetingTestResult.maskedCount ?? 0} 处敏感信息）`
                            : `展开查看完整外发脱敏提示词（已自动脱敏 ${greetingTestResult.maskedCount ?? 0} 处敏感信息）`}
                        </button>
                        {showRenderedPrompt && (
                          <pre className="max-h-56 overflow-y-auto whitespace-pre-wrap break-words rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection p-3 text-xs leading-5 text-foreground/85 font-sans">
                            {greetingTestResult.renderedPrompt}
                          </pre>
                        )}
                      </div>
                    )}
                  </div>
                )}
              </div>
            </CardContent>
          </Card>
          </fieldset>

          {/* 3. AI 参谋高级设置（置底折叠：研判标尺 + Stage 1/2 自定义提示词） */}
          <AiAdvisorPromptSettingsCard />
        </div>
      )}

      {/* ==================== Tab 3：词库与黑名单（页内二级切换，全即改即存） ==================== */}
      {activeTab === 'rules' && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div
              role="tablist"
              aria-label="词库与黑名单切换"
              className="inline-flex items-center gap-1 rounded-xl border border-border/70 bg-white/85 dark:bg-[#1a2232]/85 p-1 shadow-xs"
            >
              <button
                type="button"
                role="tab"
                aria-selected={rulesSubTab === 'skills'}
                onClick={() => setRulesSubTab('skills')}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer ${
                  rulesSubTab === 'skills'
                    ? 'bg-teal-600 text-white shadow-xs'
                    : 'text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/[0.06]'
                }`}
              >
                <BiBookOpen className="text-sm shrink-0" />
                <span>行业技能词库</span>
                {skillCatalogCount != null && (
                  <span
                    className={`rounded-full px-1.5 py-0.2 text-[10px] font-semibold tabular-nums ${
                      rulesSubTab === 'skills'
                        ? 'bg-white/20 text-white'
                        : 'bg-teal-500/12 text-teal-700 dark:text-teal-300'
                    }`}
                  >
                    {skillCatalogCount}
                  </span>
                )}
              </button>

              <button
                type="button"
                role="tab"
                aria-selected={rulesSubTab === 'blacklist'}
                onClick={() => setRulesSubTab('blacklist')}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer ${
                  rulesSubTab === 'blacklist'
                    ? 'bg-orange-600 text-white shadow-xs'
                    : 'text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/[0.06]'
                }`}
              >
                <BiBuilding className="text-sm shrink-0" />
                <span>全局黑名单</span>
                {blacklistCount != null && (
                  <span
                    className={`rounded-full px-1.5 py-0.2 text-[10px] font-semibold tabular-nums ${
                      rulesSubTab === 'blacklist'
                        ? 'bg-white/20 text-white'
                        : 'bg-orange-500/12 text-orange-700 dark:text-orange-300'
                    }`}
                  >
                    {blacklistCount}
                  </span>
                )}
              </button>
            </div>
            <span className="text-[11.5px] text-muted-foreground">
              全 4 平台与评分/行情引擎共享，修改后自动落库生效
            </span>
          </div>

          {rulesSubTab === 'skills' ? (
            <SkillCatalogPanel
              onCountChange={setSkillCatalogCount}
              initialDiscoverOpen={skillInitialDiscover}
              initialPlatform={skillInitialPlatform}
              initialTrackId={skillInitialTrackId}
            />
          ) : (
            <GlobalBlacklistPanel onCountChange={setBlacklistCount} />
          )}
        </div>
      )}

      {/* ==================== Tab 4：外观与隐私 ==================== */}
      {activeTab === 'appearance' && <AppearancePrivacyPanel />}

      {/* ==================== Tab 5：关于择栖 ==================== */}
      {activeTab === 'about' && <AboutPanel />}

      {/* Portal：可用模型悬浮下拉菜单（脱离 Card 层叠上下文，绝不被下方卡片遮挡） */}
      {modelDropdownOpen && availableModels.length > 0 && modelMenuPos && typeof document !== 'undefined' &&
        createPortal(
          <div
            ref={modelDropdownPortalRef}
            style={{
              top: `${modelMenuPos.top}px`,
              left: `${modelMenuPos.left}px`,
              width: `${modelMenuPos.width}px`,
            }}
            className="fixed z-[9999] max-h-64 overflow-y-auto rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-1"
          >
            {filteredModels.length === 0 ? (
              <div className="px-3 py-2 text-xs text-muted-foreground">
                未匹配到模型，将直接使用手动输入的「{envConfig.model}」
              </div>
            ) : (
              filteredModels.map((m) => {
                const selected = m.id === envConfig.model
                return (
                  <button
                    key={m.id}
                    type="button"
                    onClick={() => {
                      setEnvConfig((prev) => ({ ...prev, model: m.id }))
                      setModelDropdownOpen(false)
                    }}
                    className={`w-full flex items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs transition-colors ${
                      selected
                        ? 'bg-violet-500/12 text-violet-700 dark:text-violet-300 font-semibold'
                        : 'text-foreground hover:bg-slate-100 dark:hover:bg-white/10'
                    }`}
                  >
                    <div className="min-w-0 flex-1">
                      <div className="truncate font-mono text-[12px]">{m.id}</div>
                      {m.ownedBy && (
                        <div className="truncate text-[10.5px] text-muted-foreground">{m.ownedBy}</div>
                      )}
                    </div>
                    {selected && <BiCheck className="text-base text-violet-600 dark:text-violet-400 shrink-0" />}
                  </button>
                )
              })
            )}
          </div>,
          document.body
        )}

      {/* 操作结果弹框 */}
      <ConfirmDialog
        open={Boolean(showSaveDialog && saveResult)}
        onClose={() => setShowSaveDialog(false)}
        tone={saveResult?.success ? 'success' : 'danger'}
        title={saveResult?.title || (saveResult?.success ? '操作成功' : '操作失败')}
        description={saveResult?.message}
        hideCancel
        confirmLabel="知道了"
      />
    </div>
  )
}
