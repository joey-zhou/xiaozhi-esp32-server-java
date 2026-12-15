import { shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRequest } from '@/composables/useRequest'
import type { ApiResponse, PageData } from '@/types/api'

/**
 * 卡片列表：服务端分页、页码与首屏骨架状态
 */
export interface UseCardListOptions<T> {
  /** 按页取数：直接交 service 调用，业务码由执行器判 */
  fetchPage: (pageNo: number, pageSize: number) => Promise<ApiResponse<PageData<T>>>
  /** 一页几张卡片 */
  pageSize: number
  /** 取数失败且后端没给原文时的提示，默认「加载数据失败」 */
  errorText?: string
}

/** 构造时不取数，由页面在 onMounted 里调 loadData */
export function useCardList<T>(options: UseCardListOptions<T>) {
  const { t } = useI18n()
  const { executeFull } = useRequest()

  const loading = shallowRef(false)
  const items = shallowRef<T[]>([])
  const total = shallowRef(0)
  const currentPage = shallowRef(1)
  /** 取过一次数（成败都算），之前显示骨架屏 */
  const loaded = shallowRef(false)

  const loadData = async () => {
    const { ok, data } = await executeFull(() => options.fetchPage(currentPage.value, options.pageSize), {
      loadingRef: loading,
      errorText: options.errorText ?? t('common.loadDataFailed'),
    })
    if (ok && data) {
      items.value = data.list ?? []
      total.value = data.total
    }
    loaded.value = true
  }

  const changePage = (page: number) => {
    currentPage.value = page
    return loadData()
  }

  /** 删掉的是当前页最后一张时退回上一页再拉 */
  const reloadAfterRemoval = () => {
    if (items.value.length === 1 && currentPage.value > 1) {
      currentPage.value -= 1
    }
    return loadData()
  }

  return {
    loading,
    items,
    total,
    currentPage,
    pageSize: options.pageSize,
    loaded,
    loadData,
    changePage,
    reloadAfterRemoval,
  }
}
