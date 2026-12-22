export type SSEListener = { name: string; handler: (event: MessageEvent) => void };

export type BackoffConfig = {
  initialDelayMs?: number;
  maxDelayMs?: number;
  factor?: number;
  jitter?: boolean;
};

export type SSEBackoffOptions = {
  listeners: SSEListener[];
  onOpen?: () => void;
  onError?: (error: unknown, attempt: number, delayMs: number) => void;
  backoff?: BackoffConfig;
};

export type SSEBackoffClient = {
  close: () => void;
};

type Subscriber = {
  id: number;
  listeners: SSEListener[];
  onOpen?: () => void;
  onError?: SSEBackoffOptions['onError'];
};

type SharedSSEChannel = {
  url: string;
  cfg: Required<BackoffConfig>;
  es: EventSource | null;
  isOpen: boolean;
  attempt: number;
  reconnectTimer: number | null;
  subscribers: Map<number, Subscriber>;
  boundEventNames: Set<string>;
  /** 缓存最近一次初始化快照事件（connected / snapshot），新订阅者复用已有连接时立即收到初始状态 */
  lastInitialEvents: Map<string, MessageEvent>;
  /** 缓存最近一次状态增量事件（如 login-status 按 platform 去重），避免新挂载页面被旧 connected 快照覆盖回“未登录” */
  lastStateEvents: Map<string, { eventName: string; event: MessageEvent }>;
  visibilityHandler: (() => void) | null;
  unloadHandler: (() => void) | null;
};

const INITIAL_REPLAY_EVENTS = new Set(['connected', 'snapshot', 'ai-snapshot']);
const ONBOARDING_TASK_UPDATE = 'onboarding-task-update';
const AI_QUEUE_SUMMARY = 'ai-queue-summary';
const STATEFUL_REPLAY_EVENTS = new Set(['login-status', 'task-update', ONBOARDING_TASK_UPDATE, AI_QUEUE_SUMMARY]);
const EXPECTATIONS_SYNCING = 'expectations-syncing';
const EXPECTATIONS_SYNCED = 'expectations-synced';
const sharedChannels = new Map<string, SharedSSEChannel>();
let nextSubscriberId = 1;

export function readAiQueueSummary(value: unknown) {
  if (!value || typeof value !== 'object' || !('activeTotal' in value)) return null;
  const { activeTotal } = value;
  if (typeof activeTotal !== 'number' || !Number.isSafeInteger(activeTotal) || activeTotal < 0) return null;
  return {
    activeTotal,
    version: 'version' in value && typeof value.version === 'number' ? value.version : 0,
    runningLabel: activeTotal > 0 && 'runningLabel' in value && typeof value.runningLabel === 'string' ? value.runningLabel : '',
  };
}

function computeDelay(cfg: Required<BackoffConfig>, n: number): number {
  const base = Math.min(cfg.initialDelayMs * Math.pow(cfg.factor, Math.max(0, n - 1)), cfg.maxDelayMs);
  if (!cfg.jitter) return base;
  const jitter = base * 0.3 * Math.random();
  return Math.floor(base - jitter);
}

function clearReconnectTimer(ch: SharedSSEChannel) {
  if (ch.reconnectTimer != null) {
    clearTimeout(ch.reconnectTimer);
    ch.reconnectTimer = null;
  }
}

function closeUnderlying(ch: SharedSSEChannel) {
  clearReconnectTimer(ch);
  ch.isOpen = false;
  if (ch.es) {
    try {
      ch.es.close();
    } catch {}
    ch.es = null;
  }
  ch.boundEventNames.clear();
  ch.lastInitialEvents.clear();
  ch.lastStateEvents.clear();
}

// 新订阅者只接收合并后的状态。完成事件只实时派发一次，切页不重放整段历史。
function mergeQueueUpdate(ch: SharedSSEChannel, update: MessageEvent) {
  try {
    const { task, summary } = JSON.parse(update.data)
    if (!task?.id) return
    const initial = ch.lastInitialEvents.get('ai-snapshot')
    const state = initial ? JSON.parse(initial.data) : { tasks: [] }
    const tasks = [task, ...state.tasks.filter((row: { id: number }) => row.id !== task.id)]
    let finished = 0
    state.tasks = tasks.filter(row => ['QUEUED', 'COLLECTING', 'ANALYZING'].includes(row.status) || ++finished <= 50)
    if (summary) state.summary = summary
    ch.lastInitialEvents.set('ai-snapshot', new MessageEvent('ai-snapshot', { data: JSON.stringify(state) }))
  } catch { /* 损坏的增量不替换最后一次有效快照。 */ }
}

function bindEventName(ch: SharedSSEChannel, eventName: string) {
  if (!ch.es || ch.boundEventNames.has(eventName)) return;
  ch.boundEventNames.add(eventName);
  const source = ch.es;
  source.addEventListener(eventName, (ev: Event) => {
    if (ch.es !== source) return;
    const msgEvent = ev as MessageEvent;
    if (INITIAL_REPLAY_EVENTS.has(eventName)) {
      ch.lastInitialEvents.set(eventName, msgEvent);
      // 收到新的服务端完整快照（如重连后的 connected / snapshot）时，清空旧的增量状态缓存
      const onboardingUpdate = ch.lastStateEvents.get(ONBOARDING_TASK_UPDATE);
      const queueUpdate = ch.lastStateEvents.get(AI_QUEUE_SUMMARY);
      // 任务中心基础快照与 AI 明细快照独立更新，不能互相清空。
      if (eventName !== 'snapshot' || !ch.url.endsWith('/api/queue-center/stream')) ch.lastStateEvents.clear();
      // 同一条连接的任务更新可能先于 connected 到达，回放时由任务快照版本决定新旧。
      if (onboardingUpdate) ch.lastStateEvents.set(ONBOARDING_TASK_UPDATE, onboardingUpdate);
      if (queueUpdate) ch.lastStateEvents.set(AI_QUEUE_SUMMARY, queueUpdate);
    } else if (eventName === EXPECTATIONS_SYNCING || eventName === EXPECTATIONS_SYNCED) {
      try {
        const { platform, syncing } = JSON.parse(msgEvent.data);
        if (typeof platform === 'string' && platform) {
          // 切页只补齐同步状态。完成事件的刷新和设置更新只在实时收到时执行。
          const event = new MessageEvent(EXPECTATIONS_SYNCING, {
            data: JSON.stringify({ platform, syncing: eventName === EXPECTATIONS_SYNCING && syncing === true }),
          });
          ch.lastStateEvents.set(`${EXPECTATIONS_SYNCING}:${platform}`, { eventName: EXPECTATIONS_SYNCING, event });
        }
      } catch {}
    } else if (eventName === 'task-update' && ch.url.endsWith('/api/queue-center/stream')) {
      mergeQueueUpdate(ch, msgEvent)
    } else if (STATEFUL_REPLAY_EVENTS.has(eventName)) {
      try {
        const parsed = JSON.parse(String(msgEvent.data || '{}'));
        const key =
          eventName === 'login-status' && parsed?.platform
            ? `${eventName}:${String(parsed.platform)}`
            : eventName === "task-update" && parsed?.task?.id ? "task-update:" + parsed.task.id : eventName;
        ch.lastStateEvents.set(key, { eventName, event: msgEvent });
      } catch {
        ch.lastStateEvents.set(eventName, { eventName, event: msgEvent });
      }
    }
    // 快照遍历，防止回调里取消订阅影响迭代
    Array.from(ch.subscribers.values()).forEach((sub) => {
      for (const l of sub.listeners) {
        if (l.name === eventName) {
          try {
            l.handler(msgEvent);
          } catch {}
        }
      }
    });
  });
}

function bindAllSubscriberEvents(ch: SharedSSEChannel) {
  if (!ch.es) return;
  ch.subscribers.forEach((sub) => {
    for (const l of sub.listeners) {
      bindEventName(ch, l.name);
    }
  });
}

function connectChannel(ch: SharedSSEChannel) {
  if (ch.subscribers.size === 0) return;
  if (typeof window === 'undefined' || typeof EventSource === 'undefined') return;
  // 后台隐藏标签页不占用 HTTP/1.1 连接槽，切回前台时自动恢复连接
  if (typeof document !== 'undefined' && document.hidden) return;
  if (ch.es) return;

  try {
    const es = new EventSource(ch.url, { withCredentials: true });
    ch.es = es;
    ch.boundEventNames.clear();
    // 登录流只剩常驻侧栏订阅时，也要保留平台同步、向导任务与 AI 队列摘要状态。
    if (ch.url.endsWith('/api/jobs/login-status/stream')) {
      bindEventName(ch, EXPECTATIONS_SYNCING);
      bindEventName(ch, EXPECTATIONS_SYNCED);
      bindEventName(ch, ONBOARDING_TASK_UPDATE);
      bindEventName(ch, AI_QUEUE_SUMMARY);
    }
    bindAllSubscriberEvents(ch);

    es.onopen = () => {
      ch.attempt = 0;
      ch.isOpen = true;
      Array.from(ch.subscribers.values()).forEach((sub) => {
        try {
          sub.onOpen?.();
        } catch {}
      });
    };

    es.onerror = (error) => {
      closeUnderlying(ch);
      if (ch.subscribers.size === 0) return;
      if (typeof document !== 'undefined' && document.hidden) return;

      const nextAttempt = ch.attempt + 1;
      const delay = computeDelay(ch.cfg, nextAttempt);
      ch.attempt = nextAttempt;
      Array.from(ch.subscribers.values()).forEach((sub) => {
        try {
          sub.onError?.(error, nextAttempt, delay);
        } catch {}
      });
      clearReconnectTimer(ch);
      ch.reconnectTimer = window.setTimeout(() => {
        ch.reconnectTimer = null;
        connectChannel(ch);
      }, delay);
    };
  } catch (err) {
    closeUnderlying(ch);
    if (ch.subscribers.size === 0) return;
    if (typeof document !== 'undefined' && document.hidden) return;

    const nextAttempt = ch.attempt + 1;
    const delay = computeDelay(ch.cfg, nextAttempt);
    ch.attempt = nextAttempt;
    Array.from(ch.subscribers.values()).forEach((sub) => {
      try {
        sub.onError?.(err, nextAttempt, delay);
      } catch {}
    });
    clearReconnectTimer(ch);
    ch.reconnectTimer = window.setTimeout(() => {
      ch.reconnectTimer = null;
      connectChannel(ch);
    }, delay);
  }
}

function getOrCreateChannel(url: string, options: SSEBackoffOptions): SharedSSEChannel {
  const existing = sharedChannels.get(url);
  if (existing) return existing;

  const cfg: Required<BackoffConfig> = {
    initialDelayMs: options.backoff?.initialDelayMs ?? 1000,
    maxDelayMs: options.backoff?.maxDelayMs ?? 30000,
    factor: options.backoff?.factor ?? 1.7,
    jitter: options.backoff?.jitter ?? true,
  };

  const ch: SharedSSEChannel = {
    url,
    cfg,
    es: null,
    isOpen: false,
    attempt: 0,
    reconnectTimer: null,
    subscribers: new Map(),
    boundEventNames: new Set(),
    lastInitialEvents: new Map(),
    lastStateEvents: new Map(),
    visibilityHandler: null,
    unloadHandler: null,
  };

  if (typeof document !== 'undefined') {
    ch.visibilityHandler = () => {
      if (document.hidden) {
        closeUnderlying(ch);
      } else if (ch.subscribers.size > 0) {
        ch.attempt = 0;
        connectChannel(ch);
      }
    };
    document.addEventListener('visibilitychange', ch.visibilityHandler);
  }

  if (typeof window !== 'undefined') {
    ch.unloadHandler = () => {
      closeUnderlying(ch);
    };
    window.addEventListener('beforeunload', ch.unloadHandler);
  }

  sharedChannels.set(url, ch);
  return ch;
}

function destroyChannelIfEmpty(ch: SharedSSEChannel) {
  if (ch.subscribers.size > 0) return;
  closeUnderlying(ch);
  if (typeof document !== 'undefined' && ch.visibilityHandler) {
    document.removeEventListener('visibilitychange', ch.visibilityHandler);
  }
  if (typeof window !== 'undefined' && ch.unloadHandler) {
    window.removeEventListener('beforeunload', ch.unloadHandler);
  }
  sharedChannels.delete(ch.url);
}

/**
 * 创建带指数退避的共享 EventSource 客户端：
 * 1. 同 URL 在单标签页内自动复用同一条底层 SSE 连接，避免重复连接耗尽浏览器 HTTP/1.1 6 并发限制；
 * 2. 标签页切入后台时自动释放连接，切回前台瞬间重连并同步快照，多标签打开也绝不阻塞页面点击与导航。
 */
export function createSSEWithBackoff(url: string, options: SSEBackoffOptions): SSEBackoffClient {
  if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
    return { close() {} };
  }

  const ch = getOrCreateChannel(url, options);
  const subId = nextSubscriberId++;
  const sub: Subscriber = {
    id: subId,
    listeners: options.listeners,
    onOpen: options.onOpen,
    onError: options.onError,
  };
  ch.subscribers.set(subId, sub);

  if (ch.es) {
    bindAllSubscriberEvents(ch);
    // 复用已连接通道时，回放最近一次初始快照事件给新挂载组件
    if (ch.isOpen) {
      queueMicrotask(() => {
        if (!ch.subscribers.has(subId)) return;
        try {
          sub.onOpen?.();
        } catch {}
        for (const l of sub.listeners) {
          const cached = ch.lastInitialEvents.get(l.name);
          if (cached) {
            try {
              l.handler(cached);
            } catch {}
          }
        }
        // 在初始快照之后按序回放最近的状态变更事件（如 login-status），确保新切入页面拿到最新登录态
        ch.lastStateEvents.forEach(({ eventName, event }) => {
          for (const l of sub.listeners) {
            if (l.name === eventName) {
              try {
                l.handler(event);
              } catch {}
            }
          }
        });
      });
    }
  } else {
    connectChannel(ch);
  }

  let closed = false;
  return {
    close() {
      if (closed) return;
      closed = true;
      ch.subscribers.delete(subId);
      destroyChannelIfEmpty(ch);
    },
  };
}

/** 主动关闭当前标签页的全部共享 SSE 连接（用于一键锁屏或登录态失效时立即释放长连接） */
export function closeAllSSEChannels(): void {
  Array.from(sharedChannels.values()).forEach((ch) => {
    closeUnderlying(ch);
  });
}
