<script setup>
/**
 * NSkeleton —— 骨架屏占位块
 * ------------------------------------------------------------
 * 通用「内容加载中」占位：文字行、图片块、圆形头像都复用它拼装。
 * 尺寸既可传数字（px）也可传 CSS 字符串；圆角默认 8px，circle 时强制 50%。
 * 动效只做一层高光扫过，`prefers-reduced-motion` 下自动关闭。
 */
import { computed } from 'vue'

const props = defineProps({
  /** 宽：数字按 px，字符串原样使用 */
  width: { type: [String, Number], default: '100%' },
  /** 高：数字按 px，字符串原样使用（circle 时忽略，取宽度） */
  height: { type: [String, Number], default: 14 },
  /** 圆角：数字按 px，字符串原样使用 */
  radius: { type: [String, Number], default: 8 },
  /** 圆形（头像 / 图标占位） */
  circle: { type: Boolean, default: false },
  /** 行内块（放在文字行内时使用） */
  inline: { type: Boolean, default: false },
})

/**
 * 模板里写 width="48" 时 prop 是字符串 "48"，直接当 CSS 用会因缺少单位
 * 被浏览器丢弃（占位块变成 0×0）。这里把纯数字字符串统一补上 px。
 */
const cssSize = (value) => {
  if (typeof value === 'number') return `${value}px`
  const text = String(value).trim()
  return /^-?\d+(\.\d+)?$/.test(text) ? `${text}px` : text
}

const style = computed(() => {
  const width = cssSize(props.width)
  return {
    width,
    height: props.circle ? width : cssSize(props.height),
    borderRadius: props.circle ? '50%' : cssSize(props.radius),
  }
})
</script>

<template>
  <span
    class="n-skeleton"
    :class="{ 'n-skeleton--inline': inline }"
    :style="style"
    aria-hidden="true"
  />
</template>

<style scoped>
.n-skeleton {
  position: relative;
  display: block;
  overflow: hidden;
  flex: none;
  background: var(--n-skeleton-bg, var(--n-surface-soft));
}

.n-skeleton--inline {
  display: inline-block;
  vertical-align: middle;
}

.n-skeleton::after {
  content: '';
  position: absolute;
  inset: 0;
  transform: translateX(-100%);
  background: linear-gradient(
    90deg,
    transparent 0%,
    var(--n-skeleton-shine, rgba(255, 255, 255, 0.07)) 50%,
    transparent 100%
  );
  animation: n-skeleton-shimmer 1.4s ease-in-out infinite;
}

@keyframes n-skeleton-shimmer {
  to {
    transform: translateX(100%);
  }
}

@media (prefers-reduced-motion: reduce) {
  .n-skeleton::after {
    animation: none;
  }
}
</style>
