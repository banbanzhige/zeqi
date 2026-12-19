"use client"
import { usePathname } from 'next/navigation'
import { ReactNode, useMemo, useSyncExternalStore } from 'react'
import { useTheme } from 'next-themes'
import { motion } from 'framer-motion'

const emptySubscribe = () => () => {}

export default function ContentArea({
  children,
  sidebarCollapsed = false,
}: {
  children: ReactNode
  sidebarCollapsed?: boolean
}) {
  const pathname = usePathname()
  const { theme } = useTheme()
  const mounted = useSyncExternalStore(emptySubscribe, () => true, () => false)

  const accentClass = useMemo(() => {
    if (pathname.startsWith('/gxrc')) return 'accent-emerald'
    switch (pathname) {
      case '/boss':
        return 'accent-teal'
      case '/liepin':
        return 'accent-orange'
      case '/51job':
        return 'accent-amber'
      case '/zhilian':
        return 'accent-sky'
      default:
        return ''
    }
  }, [pathname])

  return (
    <main
      className={`relative flex-1 ${
        sidebarCollapsed ? 'ml-[72px]' : 'ml-60'
      } transition-[margin-left] duration-200 ease-out bg-background content-bg ${accentClass} min-h-screen min-w-0`}
    >
      {/* 大肥鱼皮肤专属：仅在激活大肥鱼皮肤时挂载右下角立绘，避免其他皮肤首屏下载多余图片 */}
      {mounted && theme === 'whale' && (
        <div
          aria-hidden="true"
          className="whale-only pointer-events-none select-none fixed right-0 bottom-0 z-0"
        >
          <img
            src="/whale-corner-rice.webp"
            alt=""
            loading="lazy"
            draggable={false}
            className="hidden sm:block w-[clamp(300px,34vw,520px)] max-h-[52vh] h-auto object-contain object-right-bottom opacity-[0.76]"
          />
        </div>
      )}
      <motion.div
        key={pathname}
        initial={{ opacity: 0, y: 12 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.25, ease: "easeOut" }}
        className="relative z-10 container py-7"
      >
        {children}
      </motion.div>
    </main>
  )
}
