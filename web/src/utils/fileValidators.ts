/**
 * 文件上传校验规则表
 *
 * 校验器只做判定，不弹提示：合法返回 true，非法返回 i18n key 与要填进文案的上限、格式清单，由调用方翻译后展示。
 * accept 与 validate 共用同一份扩展名清单，避免选择器放行的格式在校验这一步被拦
 */
import {
  ALLOWED_AUDIO_TYPES,
  ALLOWED_IMAGE_TYPES,
  MAX_AUDIO_SIZE,
  MAX_IMAGE_SIZE
} from '@/constants/api'

/** 文案里要写的大小上限与格式清单，按 constants/api.ts 与扩展名清单算出来，语言包不写死 */
export type ValidatorHint = {
  size: string
  formats: string
}

/** 校验不过时的提示：i18n key 与填进文案的参数 */
export interface ValidationFailure {
  key: string
  params: ValidatorHint
}

/**
 * 文件验证器
 */
export interface FileValidator {
  /**
   * 传给 <a-upload> / input[type=file] 的 accept 串，只影响选择器过滤
   */
  accept: string

  /** 「支持哪些格式、不超过多大」这类提示用的参数 */
  hint: ValidatorHint

  /**
   * 验证文件是否合法
   * @param file 要验证的文件
   * @returns 合法返回 true，否则返回提示的 i18n key 与参数
   */
  validate: (file: File) => true | ValidationFailure
}

// 扩展名清单真源 UploadPolicy.java Category，UploadLimitsContractTest 读这里核对
/** 音频扩展名白名单 */
const AUDIO_EXTENSIONS = ['.wav', '.mp3', '.m4a', '.flac', '.ogg', '.opus', '.aac']

/** 图片扩展名白名单，与 ALLOWED_IMAGE_TYPES 的 MIME 列表一一对应 */
const IMAGE_EXTENSIONS = ['.jpg', '.jpeg', '.png', '.gif', '.webp']

function hintOf(maxSize: number, extensions: string[]): ValidatorHint {
  return {
    size: `${maxSize / 1024 / 1024}MB`,
    formats: extensions.map(ext => ext.slice(1).toUpperCase()).join(', '),
  }
}

const AUDIO_HINT = hintOf(MAX_AUDIO_SIZE, AUDIO_EXTENSIONS)
const IMAGE_HINT = hintOf(MAX_IMAGE_SIZE, IMAGE_EXTENSIONS)
/** 扩展名判定统一走小写比对，浏览器给的文件名大小写不固定 */
function hasExtension(file: File, extensions: string[]): boolean {
  const name = file.name.toLowerCase()
  return extensions.some(ext => name.endsWith(ext))
}

/**
 * 预定义的文件验证器
 */
export const fileValidators = {
  /**
   * 音频文件验证器
   */
  audio: {
    accept: AUDIO_EXTENSIONS.join(','),
    hint: AUDIO_HINT,

    validate: (file: File) => {
      // 浏览器对部分音频（如 .m4a）不给 type 或给的不是标准 MIME，回退按扩展名判定
      const isAudio = ALLOWED_AUDIO_TYPES.includes(file.type) || hasExtension(file, AUDIO_EXTENSIONS)

      if (!isAudio) {
        return { key: 'common.audioFormatError', params: AUDIO_HINT }
      }

      if (file.size >= MAX_AUDIO_SIZE) {
        return { key: 'common.audioSizeError', params: AUDIO_HINT }
      }

      return true
    }
  } as FileValidator,

  /**
   * 图片文件验证器
   */
  image: {
    accept: IMAGE_EXTENSIONS.join(','),
    hint: IMAGE_HINT,

    validate: (file: File) => {
      // 浏览器对部分来源（如剪贴板粘贴）不给标准 MIME，回退按扩展名判定
      const isImage = ALLOWED_IMAGE_TYPES.includes(file.type) || hasExtension(file, IMAGE_EXTENSIONS)

      if (!isImage) {
        return { key: 'common.onlyImageFiles', params: IMAGE_HINT }
      }

      if (file.size >= MAX_IMAGE_SIZE) {
        return { key: 'common.imageSizeLimit', params: IMAGE_HINT }
      }

      return true
    }
  } as FileValidator
}
