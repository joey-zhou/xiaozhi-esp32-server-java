import type { AxiosProgressEvent } from 'axios'
import { http } from './request'
import api from './api'
import { UPLOAD_TIMEOUT } from '@/constants/api'
import type { FileUploadResp } from '@/types/upload'

// axios 实例默认 30s 超时，大文件会被中途打断，上传单独放宽

/**
 * 通用文件上传
 * @param type 文件类型: avatar 等
 * @param onProgress 上传进度，百分比整数
 */
export function uploadFile(file: File, type: string, onProgress?: (percent: number) => void) {
  const formData = new FormData()
  formData.append('file', file)
  formData.append('type', type)

  return http.postMultipart<FileUploadResp>(api.upload, formData, {
    timeout: UPLOAD_TIMEOUT,
    onUploadProgress: (event: AxiosProgressEvent) => {
      if (onProgress && event.total) {
        onProgress(Math.round((event.loaded * 100) / event.total))
      }
    },
  })
}
