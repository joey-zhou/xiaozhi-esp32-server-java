import { describe, it, expect } from 'vitest'
import { fileValidators as validators, type FileValidator } from '../fileValidators'

/** 下面的用例只看判定结果，失败时比对 i18n key */
function keyed(validator: FileValidator) {
  return {
    ...validator,
    validate: (file: File) => {
      const result = validator.validate(file)
      return result === true ? true : result.key
    },
  }
}

const fileValidators = {
  audio: keyed(validators.audio),
  image: keyed(validators.image),
}

function mockFile(name: string, size = 1024, type = ''): File {
  const file = new File([], name, { type })
  Object.defineProperty(file, 'size', { value: size })
  return file
}

describe('fileValidators', () => {
  it('audio 校验：支持白名单扩展名或 MIME，拦截超 10MB 及非白名单格式', () => {
    const v = fileValidators.audio
    expect(v.validate(mockFile('SAMPLE.M4A'))).toBe(true)
    expect(v.validate(mockFile('sample', 1024, 'audio/mp3'))).toBe(true)
    expect(v.validate(mockFile('sample.mp3', 0, 'audio/mp3'))).toBe(true)
    expect(v.validate(mockFile('sample.weba', 1024, 'audio/webm'))).toBe('common.audioFormatError')
    expect(v.validate(mockFile('sample', 1024, ''))).toBe('common.audioFormatError')
    expect(v.validate(mockFile('sample.wav', 10 * 1024 * 1024 - 1))).toBe(true)
    expect(v.validate(mockFile('sample.wav', 10 * 1024 * 1024))).toBe('common.audioSizeError')
  })

  it('image 校验：支持位图白名单，拦截 SVG 脚本载体与 >= 2MB 文件', () => {
    const v = fileValidators.image
    expect(v.validate(mockFile('a.png', 1024, 'image/png'))).toBe(true)
    expect(v.validate(mockFile('a.webp'))).toBe(true)
    expect(v.validate(mockFile('logo.svg', 1024, 'image/svg+xml'))).toBe('common.onlyImageFiles')
    expect(v.validate(mockFile('a.png', 2 * 1024 * 1024 - 1, 'image/png'))).toBe(true)
    expect(v.validate(mockFile('a.png', 2 * 1024 * 1024, 'image/png'))).toBe('common.imageSizeLimit')
  })

  it('校验器 accept 声明的所有扩展名均能通过自身 validate', () => {
    for (const name of ['audio', 'image'] as const) {
      const validator = fileValidators[name]
      for (const ext of validator.accept.split(',')) {
        expect(validator.validate(mockFile(`sample${ext}`)), `${name}:${ext}`).toBe(true)
      }
    }
  })

  it('大小上限与格式清单按常量和扩展名清单算出来，语言包不写死', () => {
    const tooBig = mockFile('a.wav', 50 * 1024 * 1024)
    expect(validators.audio.validate(tooBig)).toEqual({
      key: 'common.audioSizeError',
      params: validators.audio.hint,
    })
    expect(validators.audio.hint.size).toBe('10MB')
    expect(validators.audio.hint.formats).toContain('OPUS')
    expect(validators.image.hint).toEqual({ size: '2MB', formats: 'JPG, JPEG, PNG, GIF, WEBP' })
  })
})
