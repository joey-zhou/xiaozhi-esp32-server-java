<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useAuth } from '@/composables/useAuth'
import { ROUTES } from '@/router/routes'

// 微信扫码后回到这里，带着 code 与 state 换登录态
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const { wechatLogin } = useAuth()
const failed = ref(false)

onMounted(async () => {
  const { code, state } = route.query
  if (typeof code !== 'string' || typeof state !== 'string' || !code || !state) {
    failed.value = true
    return
  }
  failed.value = !(await wechatLogin(code, state))
})

function backToLogin() {
  router.replace(ROUTES.LOGIN)
}
</script>

<template>
  <div class="wechat-login-page">
    <a-result v-if="failed" status="warning" :title="t('auth.wechatLoginFailed')">
      <template #extra>
        <a-button type="primary" @click="() => backToLogin()">{{ t('auth.backToLogin') }}</a-button>
      </template>
    </a-result>
    <a-spin v-else size="large" :tip="t('auth.wechatLoggingIn')" />
  </div>
</template>

<style scoped lang="scss">
.wechat-login-page {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
}
</style>
