import { message } from 'ant-design-vue'
import { i18n } from '@/locales'
import { STORAGE_CHUNK_RELOAD_AT } from '@/constants/storage'

/** 两次自动刷新的间隔小于它就不再刷新 */
const RELOAD_INTERVAL = 10000

/** 部署新版本后旧的 chunk 文件被删，动态导入会失败 */
export function isChunkLoadError(error: unknown): boolean {
  const text = error instanceof Error ? error.message : String((error as { message?: unknown } | null)?.message ?? '')
  return text.includes('Failed to fetch dynamically imported module') ||
    text.includes('Importing a module script failed') ||
    (text.includes('Failed to fetch') && /\.js/.test(text))
}

/** 刷新一次拿新版本；刚刷新过还失败就不是版本问题，停下来提示，免得循环刷新 */
export function reloadForChunkError() {
  const lastReloadAt = Number(sessionStorage.getItem(STORAGE_CHUNK_RELOAD_AT) || 0)
  if (Date.now() - lastReloadAt < RELOAD_INTERVAL) {
    message.error({ content: i18n.global.t('error.chunkLoadFailed'), key: 'chunk-reload' })
    return
  }
  sessionStorage.setItem(STORAGE_CHUNK_RELOAD_AT, String(Date.now()))
  message.warning({ content: i18n.global.t('error.pageUpdated'), key: 'chunk-reload' })
  setTimeout(() => window.location.reload(), 1000)
}

/** 导航成功说明 chunk 能正常加载，清掉熔断标记 */
export function clearChunkReloadMark() {
  sessionStorage.removeItem(STORAGE_CHUNK_RELOAD_AT)
}
