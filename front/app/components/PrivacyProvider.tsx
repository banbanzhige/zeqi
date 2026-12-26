"use client"

import { createContext, useCallback, useContext, useEffect, useLayoutEffect } from "react"
import { useLocalStorageValue } from "@/lib/useLocalStorageValue"

const PRIVACY_STORAGE_KEY = "zeqi-privacy-mode-v1"

/**
 * 统一判断全局隐私演示快捷键（Windows/Linux 为 Alt + P，macOS 为 Option + P 兼容 KeyP）。
 * 供全局监听与同源远程画布 iframe 复用，避免双端逻辑分叉。
 */
export function isPrivacyShortcutEvent(
  event: Pick<KeyboardEvent, "altKey" | "ctrlKey" | "metaKey" | "shiftKey" | "key" | "code">
): boolean {
  return (
    event.altKey &&
    !event.ctrlKey &&
    !event.metaKey &&
    !event.shiftKey &&
    ((event.key || "").toLowerCase() === "p" || event.code === "KeyP")
  )
}

type PrivacyContextValue = {
  privacyMode: boolean
  setPrivacyMode: (next: boolean) => void
  togglePrivacyMode: () => void
}

const PrivacyContext = createContext<PrivacyContextValue>({
  privacyMode: false,
  setPrivacyMode: () => {},
  togglePrivacyMode: () => {},
})

/**
 * 全局隐私演示模式（小眼睛开关）：
 * 用于面试共享屏幕、录屏或向朋友展示时一键遮蔽个人简历、期望薪资底线、谈薪复盘笔记与 API 密钥。
 */
export function PrivacyProvider({ children }: { children: React.ReactNode }) {
  const [savedPrivacyMode, setSavedPrivacyMode] = useLocalStorageValue(PRIVACY_STORAGE_KEY)
  const privacyMode = savedPrivacyMode === "1"

  useLayoutEffect(() => {
    document.documentElement.classList.toggle("privacy-mode", privacyMode)
  }, [privacyMode])

  const setPrivacyMode = useCallback((next: boolean) => {
    setSavedPrivacyMode(next ? "1" : "0")
  }, [setSavedPrivacyMode])

  const togglePrivacyMode = useCallback(() => {
    setSavedPrivacyMode((current) => current === "1" ? "0" : "1")
  }, [setSavedPrivacyMode])

  // 全局快捷键 Alt+P（macOS Option+P）一键切换隐私模式（输入文本时不抢焦点；长按重复事件仅拦截默认行为不重复翻转）
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (!isPrivacyShortcutEvent(event)) return
      const target = event.target as HTMLElement | null
      const tag = target?.tagName?.toLowerCase()
      if (tag === "input" || tag === "textarea" || target?.isContentEditable) {
        return
      }
      event.preventDefault()
      if (event.repeat) return
      togglePrivacyMode()
    }
    window.addEventListener("keydown", onKeyDown)
    return () => window.removeEventListener("keydown", onKeyDown)
  }, [togglePrivacyMode])

  return (
    <PrivacyContext.Provider value={{ privacyMode, setPrivacyMode, togglePrivacyMode }}>
      {children}
    </PrivacyContext.Provider>
  )
}

export function usePrivacy() {
  return useContext(PrivacyContext)
}
