/**
 * 日期时间工具函数
 * 全站唯一的时间解析与格式化入口，视图里不要再写内联实现
 */
import dayjs, { type Dayjs } from 'dayjs'
import { i18n } from '@/locales'

/** 可接受的时间入参：后端时间串、时间戳、Date、日期组件给的 Dayjs，空值一律走 defaultValue */
export type DateInput = string | number | Date | Dayjs | null

/**
 * 解析时间；后端的「yyyy-MM-dd HH:mm:ss」不在 ECMAScript 规定的解析格式内，
 * 交给 dayjs 按固定规则解析，不依赖浏览器对 new Date(字符串) 的宽松处理
 */
export function parseDateTime(value?: DateInput): Date | null {
  if (value === undefined || value === null || value === '') return null
  const parsed = dayjs(value)
  return parsed.isValid() ? parsed.toDate() : null
}

const toDate = parseDateTime

/** 取当前语言，交给 toLocale* 决定日期书写顺序 */
function currentLocale(): string {
  return i18n.global.locale.value
}

/**
 * 格式化为本地日期字符串
 * @param value - 时间值
 * @param defaultValue - 空值或非法值时的返回
 */
export function formatDate(value?: DateInput, defaultValue: string = '-'): string {
  const date = toDate(value)
  if (!date) return defaultValue
  return date.toLocaleDateString(currentLocale())
}

/**
 * 格式化为本地日期时间字符串
 * @param value - 时间值
 * @param defaultValue - 空值或非法值时的返回
 */
export function formatDateTime(value?: DateInput, defaultValue: string = '-'): string {
  const date = toDate(value)
  if (!date) return defaultValue
  return date.toLocaleString(currentLocale())
}

/**
 * 格式化为「月-日 时:分」，用于会话列表这类只需要区分近期条目的场景
 * @param value - 时间值
 * @param defaultValue - 空值或非法值时的返回
 */
export function formatShortDateTime(value?: DateInput, defaultValue: string = '-'): string {
  const date = toDate(value)
  if (!date) return defaultValue
  const hours = date.getHours().toString().padStart(2, '0')
  const minutes = date.getMinutes().toString().padStart(2, '0')
  return `${date.getMonth() + 1}-${date.getDate()} ${hours}:${minutes}`
}

/**
 * 格式化为「HH:mm:ss」，不含日期，24 小时制，用于图表 X 轴这类只需要区分同一天内时刻的场景
 * @param value - 时间值，缺省取当前时刻
 * @param defaultValue - 非法值时的返回
 */
export function formatClockTime(value: DateInput = new Date(), defaultValue: string = '-'): string {
  const date = toDate(value)
  if (!date) return defaultValue
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

/**
 * 格式化为「yyyy-MM-dd HH:mm:ss」，与后端 @JsonFormat 的书写一致，不随语言变化
 * @param value - 时间值
 * @param defaultValue - 空值或非法值时的返回
 */
export function formatBackendDateTime(value?: DateInput, defaultValue: string = '-'): string {
  const date = toDate(value)
  return date ? dayjs(date).format('YYYY-MM-DD HH:mm:ss') : defaultValue
}

/**
 * 导出文件名里的时刻「yyyy-MM-dd_HH-mm-ss」，不含文件名不许出现的冒号
 * @param value - 时间值，缺省取当前时刻
 */
export function formatFileTimestamp(value: DateInput = new Date()): string {
  const date = toDate(value) ?? new Date()
  return dayjs(date).format('YYYY-MM-DD_HH-mm-ss')
}

/**
 * 消息列表的时间戳：今天、昨天写「今天 HH:mm」这类，更早的写「MM-DD HH:mm」
 * @param value - 消息时间
 * @param now - 当前时刻，同一次渲染里各条共用一个
 */
export function formatMessageTimestamp(value: DateInput, now: Date = new Date()): string {
  const date = toDate(value)
  if (!date) return ''
  const time = dayjs(date)
  const today = dayjs(now)
  if (time.isSame(today, 'day')) {
    return i18n.global.t('message.timeFormat.today', { time: time.format('HH:mm') })
  }
  if (time.isSame(today.subtract(1, 'day'), 'day')) {
    return i18n.global.t('message.timeFormat.yesterday', { time: time.format('HH:mm') })
  }
  return time.format('MM-DD HH:mm')
}

/**
 * 相对时间描述，超过 7 天回退为日期
 * @param value - 时间值
 * @param defaultValue - 空值或非法值时的返回
 */
export function getRelativeTime(value?: DateInput, defaultValue: string = '-'): string {
  const date = toDate(value)
  if (!date) return defaultValue

  const seconds = Math.floor((Date.now() - date.getTime()) / 1000)
  const minutes = Math.floor(seconds / 60)
  const hours = Math.floor(minutes / 60)
  const days = Math.floor(hours / 24)

  if (seconds < 60) return i18n.global.t('time.justNow')
  if (minutes < 60) return i18n.global.t('time.minutesAgo', { count: minutes })
  if (hours < 24) return i18n.global.t('time.hoursAgo', { count: hours })
  if (days < 7) return i18n.global.t('time.daysAgo', { count: days })

  return formatDate(date, defaultValue)
}
