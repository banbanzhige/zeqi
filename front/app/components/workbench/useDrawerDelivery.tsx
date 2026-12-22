'use client'

import { useEffect, useState } from 'react'
import type { BossJob } from '@/app/boss/analysis/BossJobDetailDrawer'
import BossGreetingConfirmModal from '@/app/boss/components/BossGreetingConfirmModal'
import PlatformSingleDeliverModal from './PlatformSingleDeliverModal'
import { SINGLE_DELIVER_FINISHED_EVENT, useSingleDeliver, type SingleDeliverFinishedDetail } from '../SingleDeliverProvider'
import { getPlatformDescriptor, type PlatformId } from '@/lib/platforms'

/** 行情和探索只为已经由本地推荐详情接口解析的岗位提供站内确认。 */
export function useDrawerDelivery(platform: PlatformId, job: BossJob | null, track: number | null, refresh: () => void) {
  const queue = useSingleDeliver()
  const [target, setTarget] = useState<{ platform: PlatformId; job: BossJob; trackId: number | null; draft?: string }>()
  const [error, setError] = useState<string>()
  const id = job?.id
  const supported = !!id && id > 0 && getPlatformDescriptor(platform).supportsSingleDeliver
  const busy = !!id && (queue.isJobSending(platform, id) || queue.isSubmitting(platform, id))
  useEffect(() => { setTarget(undefined); setError(undefined) }, [platform, id, track])
  useEffect(() => {
    if (!supported) return
    const finished = (event: Event) => {
      const receipt = (event as CustomEvent<SingleDeliverFinishedDetail>).detail
      if (receipt.platform === platform && receipt.jobId === id && (receipt.success || receipt.jobClosed)) refresh()
    }
    window.addEventListener(SINGLE_DELIVER_FINISHED_EVENT, finished)
    return () => window.removeEventListener(SINGLE_DELIVER_FINISHED_EVENT, finished)
  }, [platform, id, supported, refresh])

  const open = (row: BossJob, draft?: string, explicitTrackId?: number | null) => {
    if (!supported || row.id !== id || busy) return
    setError(undefined)
    setTarget({ platform, job: row, trackId: explicitTrackId ?? track ?? row.bestTrackId ?? null, draft })
  }
  const close = () => setTarget(undefined)
  const modal = !target || target.platform !== platform || target.job.id !== id ? null : platform === 'boss'
    ? <BossGreetingConfirmModal job={target.job} trackId={target.trackId} initialGreeting={target.draft}
        sending={busy} onClose={close} onConfirm={async (row, options) => {
          const result = await queue.startBossDeliver(row, options)
          if (!result.accepted) return result.error || '请刷新后核对是否已加入队列'
          setTarget(current => current === target ? undefined : current)
          return null
        }} />
    : <PlatformSingleDeliverModal platform={platform} job={{ ...target.job, trackId: target.trackId }}
        submitting={busy} errorText={error} onClose={close} onConfirm={async row => {
          const result = await queue.startPlatformDeliver(platform, row)
          if (result.accepted) setTarget(current => current === target ? undefined : current)
          else setError(result.error || '请刷新后核对是否已加入队列')
        }} />
  return { onDeliver: supported ? open : undefined, deliveringId: busy ? id : undefined, modal }
}
