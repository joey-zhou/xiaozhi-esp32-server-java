<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{
  /** 正在进行的准备工作，取值见 ChatToken：vision 在看图；不传就是在思考 */
  activity?: string
}>()

const { t } = useI18n()

const label = computed(() => {
  if (props.activity === 'vision') {
    return t('chat.activityVision')
  }
  return t('chat.thinkingInProgress')
})
</script>

<template>
  <span class="shimmer">{{ label }}</span>
</template>

<style scoped>
.shimmer {
  font-size: 13px;
  line-height: 18px;
  font-weight: 500;
  letter-spacing: -0.005em;
  color: transparent;
  -webkit-text-fill-color: transparent;
  background: linear-gradient(
    90deg,
    var(--ant-color-text-tertiary) 0%,
    var(--ant-color-text-tertiary) 30%,
    color-mix(in srgb, var(--ant-color-text-tertiary) 45%, transparent) 45%,
    color-mix(in srgb, var(--ant-color-text-tertiary) 45%, transparent) 55%,
    var(--ant-color-text-tertiary) 70%,
    var(--ant-color-text-tertiary) 100%
  );
  background-size: 300% 100%;
  -webkit-background-clip: text;
  background-clip: text;
  animation: label-shine 2.25s cubic-bezier(0.25, 0.1, 0.25, 1) infinite;
}

@keyframes label-shine {
  0%,
  18% {
    background-position: 100% 0;
  }
  82%,
  100% {
    background-position: 0% 0;
  }
}

</style>
