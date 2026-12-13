import { shallowRef, computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRequest } from '@/composables/useRequest'
import type { ApiResponse } from '@/types/api'

/**
 * 卡片列表管理 Composable
 * 用于管理卡片式列表的搜索、加载、骨架屏等功能
 */

export interface UseCardListOptions<T extends object> {
  /**
   * 取数：直接交 service 调用，业务码由执行器判；返回列表或分页结果都行
   */
  fetchData: () => Promise<ApiResponse<T[] | { list?: T[] | null } | null>>
  
  /**
   * 搜索字段（支持多字段搜索）
   */
  searchFields: (keyof T)[]
  
  /**
   * 默认骨架屏数量
   */
  defaultSkeletonCount?: number
}

/** 构造时不取数，由页面在 onMounted 里调 loadData */
export function useCardList<T extends object>(options: UseCardListOptions<T>) {
  const { t } = useI18n()
  const { executeFull } = useRequest()
  
  // 加载状态
  const loading = shallowRef(false)
  
  // 搜索关键词
  const searchQuery = shallowRef('')
  
  // 所有数据（使用 shallowRef 避免深层响应式）
  const allItems = shallowRef<T[]>([])
  
  // 过滤后的数据
  const filteredItems = computed(() => {
    if (!searchQuery.value.trim()) {
      return allItems.value
    }
    
    const query = searchQuery.value.toLowerCase()
    return allItems.value.filter(item => {
      return options.searchFields.some(field => {
        const value = item[field as keyof T]
        if (value === null || value === undefined) {
          return false
        }
        return String(value).toLowerCase().includes(query)
      })
    })
  })
  
  // 骨架屏数量（动态计算）
  const skeletonCount = computed(() => {
    // 如果正在加载且没有数据，显示默认数量
    if (loading.value && allItems.value.length === 0) {
      return options.defaultSkeletonCount || 6
    }
    // 如果有数据，根据实际数量显示（最多6个）
    return Math.max(1, Math.min(allItems.value.length, 6))
  })
  
  // 是否为空
  const isEmpty = computed(() => {
    return !loading.value && filteredItems.value.length === 0
  })
  
  // 是否有数据
  const hasData = computed(() => {
    return filteredItems.value.length > 0
  })
  
  /**
   * 加载数据
   */
  const loadData = async () => {
    const { ok, data } = await executeFull(() => options.fetchData(), {
      loadingRef: loading,
      errorText: t('common.loadDataFailed'),
    })
    if (ok) {
      allItems.value = Array.isArray(data) ? data : (data?.list ?? [])
    }
  }

  return {
    loading,
    filteredItems,
    skeletonCount,
    isEmpty,
    hasData,
    loadData
  }
}
