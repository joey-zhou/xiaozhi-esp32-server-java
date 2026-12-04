import { describe, it, expect } from 'vitest'
import {
  formatCompact,
  formatDecimal,
  formatMilliseconds,
  formatDuration,
  formatPercentage,
  formatBytes,
  formatSecondsToClock,
} from '../format'

describe('format', () => {
  it('formatCompact 处理空值、正负千/百万级缩写与小整数', () => {
    expect(formatCompact(undefined)).toBe('0')
    expect(formatCompact(0)).toBe('0')
    expect(formatCompact(NaN)).toBe('0')
    expect(formatCompact(42)).toBe('42')
    expect(formatCompact(1500)).toBe('1.5K')
    expect(formatCompact(2500000)).toBe('2.5M')
    expect(formatCompact(-1500)).toBe('-1.5K')
  })

  it('formatDecimal / formatMilliseconds / formatDuration 处理空值、精度与量级换算', () => {
    expect(formatDecimal(undefined)).toBe('--')
    expect(formatDecimal(3.14159)).toBe('3.1')
    expect(formatDecimal(3.14159, 2)).toBe('3.14')

    expect(formatMilliseconds(undefined)).toBe('--')
    expect(formatMilliseconds(123.456)).toBe('123 ms')
    expect(formatMilliseconds(123.456, 1)).toBe('123.5 ms')

    expect(formatDuration(undefined)).toBe('--')
    expect(formatDuration(0, '-')).toBe('-')
    expect(formatDuration(0.456)).toBe('0.46 ms')
    expect(formatDuration(123.6)).toBe('124 ms')
    expect(formatDuration(5234)).toBe('5.23 s')
    expect(formatDuration(-5000)).toBe('-5.00 s')
  })

  it('formatPercentage 处理空值与指定精度百分比', () => {
    expect(formatPercentage(undefined)).toBe('--')
    expect(formatPercentage(NaN)).toBe('--')
    expect(formatPercentage(0.123)).toBe('12.3%')
    expect(formatPercentage(0.12345, 2)).toBe('12.35%')
    expect(formatPercentage(0.12345, 0)).toBe('12%')
  })

  it('formatBytes 按 B/KB/MB/GB 换算并保留负号与空值兜底', () => {
    expect(formatBytes(0)).toBe('0 B')
    expect(formatBytes(undefined)).toBe('0 B')
    expect(formatBytes(NaN)).toBe('0 B')
    expect(formatBytes(512)).toBe('512 B')
    expect(formatBytes(1536)).toBe('1.5 KB')
    expect(formatBytes(1572864)).toBe('1.5 MB')
    expect(formatBytes(2684354560)).toBe('2.50 GB')
    expect(formatBytes(-1024)).toBe('-1.0 KB')
  })

  it('formatSecondsToClock 输出不封顶分:秒并截断小数与非法值', () => {
    expect(formatSecondsToClock(5)).toBe('0:05')
    expect(formatSecondsToClock(65.9)).toBe('1:05')
    expect(formatSecondsToClock(6000)).toBe('100:00')
    expect(formatSecondsToClock(undefined)).toBe('0:00')
    expect(formatSecondsToClock(-5)).toBe('0:00')
  })
})
