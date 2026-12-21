/**
 * 自由文本标签 / 关键词统一拆分与去重工具。
 *
 * 仅按中英文逗号、中文顿号、中英文分号与换行拆分；
 * 严格保留空格、斜杠（Excel/PPT、A/B测试）、加号（C++）、井号（C#）、点号（Node.js）等词内语义符号。
 */
export const TAG_SPLIT_REGEX = /[,，、;；\r\n]+/
export const TAG_DELIMITER_TEST = /[,，、;；\r\n]/
export const TAG_TRAILING_DELIMITER_TEST = /[,，、;；\r\n]\s*$/

const CONTROL_CHARS_REGEX = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g

/** 将输入文本按安全分隔符拆分为词条列表（保留词内空格与符号）。 */
export function splitTagInput(raw: string): string[] {
  if (!raw) return []
  return raw
    .replace(CONTROL_CHARS_REGEX, '')
    .split(TAG_SPLIT_REGEX)
    .map((s) => s.trim())
    .filter(Boolean)
}

/** 合并已有与新增词条，忽略英文大小写去重并保留首次出现的写法。 */
export function mergeTagsCaseInsensitive(
  existing: readonly string[],
  incoming: readonly string[],
  maxCount?: number
): string[] {
  const seen = new Set<string>()
  const merged: string[] = []
  const push = (item: string) => {
    const trimmed = item.replace(CONTROL_CHARS_REGEX, '').trim()
    if (!trimmed) return
    const key = trimmed.toLowerCase()
    if (seen.has(key)) return
    if (typeof maxCount === 'number' && merged.length >= maxCount) return
    seen.add(key)
    merged.push(trimmed)
  }
  for (const item of existing) {
    if (item) push(item)
  }
  for (const item of incoming) {
    if (item) push(item)
  }
  return merged
}

/** 拆分并忽略大小写去重。 */
export function parseTagStringCaseInsensitive(raw: string, maxCount?: number): string[] {
  return mergeTagsCaseInsensitive([], splitTagInput(raw), maxCount)
}

/** 判断列表是否已包含某词条（忽略英文大小写）。 */
export function hasTagCaseInsensitive(values: readonly string[], target: string): boolean {
  const key = target.trim().toLowerCase()
  if (!key) return false
  return values.some((v) => v.trim().toLowerCase() === key)
}
