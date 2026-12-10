/**
 * 资源 URL 处理工具
 */
import type { FileUploadResp } from '@/types/upload'

/**
 * 把后端返回的资源路径拼成可访问的 URL
 * 未配置 VITE_BACKEND_URL 时返回相对路径，由同源或反向代理承载，
 * 不做 localhost 兜底，避免生产漏配时静默把全站图片音频指到本机
 */
// 页面本身是 https 时，把明文 http 资源地址升级成 https，避免被 Mixed Content 拦截；
// 页面是 http 时原样返回，不影响本地开发
function upgradeToPageProtocol(url: string): string {
  if (typeof window !== 'undefined' && window.location.protocol === 'https:') {
    return url.replace(/^http:\/\//, 'https://')
  }
  return url
}

export function getResourceUrl(path?: string): string | undefined {
  if (!path) return undefined

  // 如果已经是完整URL，直接返回
  if (path.startsWith('http://') || path.startsWith('https://')) {
    return upgradeToPageProtocol(path)
  }

  // 去掉开头的斜杠，拼接时统一补一个
  const relativePath = path.replace(/^\/+/, '')

  // 后端地址尾部的斜杠要剥掉，否则拼出双斜杠
  const backendUrl = (import.meta.env.VITE_BACKEND_URL || '').replace(/\/+$/, '')

  if (backendUrl) {
    return upgradeToPageProtocol(`${backendUrl}/${relativePath}`)
  }

  // 未配置后端地址时走相对路径
  return `/${relativePath}`
}

/**
 * 上传结果里入库用的路径：本地存储取相对路径，不把主机名写死进库；
 * 云存储只有签名 URL，后端入库时剥签名、下发时重签
 */
export function storedPathOf(uploaded: FileUploadResp): string {
  return uploaded.relativePath || uploaded.url
}
