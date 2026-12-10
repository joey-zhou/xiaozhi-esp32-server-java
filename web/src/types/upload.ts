/** 通用上传的结果，对应后端 FileUploadResp */
export interface FileUploadResp {
  /** 原始文件名 */
  fileName?: string
  /** 存储用的新文件名 */
  newFileName?: string
  /** 文件内容 SHA-256 哈希 */
  hash?: string
  /** 文件访问地址 */
  url: string
  /** 本地存储时的裸相对路径，云存储不返回 */
  relativePath?: string
}
