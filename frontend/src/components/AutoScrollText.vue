<script setup>
/**
 * AutoScrollText —— 单行文本超宽时自动从右往左循环滚动
 * ------------------------------------------------------------
 *  - 文本不超宽：原样静态显示，不滚动
 *  - 文本超宽：复制一段相同文本，按「文本宽 + 段间距」匀速循环，无滚动条、不省略
 *  - 悬停暂停，移开继续；字号、颜色、字重全部继承外部
 */
import { ref, computed, watch, onMounted, onUnmounted, nextTick } from 'vue'

const props = defineProps({
  /** 要显示的文本 */
  text: { type: String, default: '' },
  /** 最大展示宽度（px），超出后开始滚动 */
  maxWidth: { type: Number, default: 240 },
  /** 滚动速度（px/s） */
  speed: { type: Number, default: 40 },
  /** 循环时两段文本之间的间距（px） */
  gap: { type: Number, default: 32 },
})

const boxRef = ref(null)
const rulerRef = ref(null)

/** 文本实际宽度 */
const textWidth = ref(0)
/** 容器可用宽度 */
const boxWidth = ref(0)

/** 是否需要滚动（留 0.5px 余量，避免亚像素误判） */
const overflowing = computed(() => textWidth.value > boxWidth.value + 0.5)

function measure() {
  const box = boxRef.value
  const ruler = rulerRef.value
  if (!box || !ruler) return
  boxWidth.value = box.clientWidth
  textWidth.value = ruler.offsetWidth
}

/** 一个完整循环的位移 = 文本宽 + 段间距 */
const scrollDistance = computed(() => textWidth.value + props.gap)

const trackStyle = computed(() => {
  if (!overflowing.value) return {}
  const distance = scrollDistance.value
  if (distance <= 0) return {}
  return {
    '--ast-distance': `${distance}px`,
    animationDuration: `${Math.max(2000, Math.round((distance / props.speed) * 1000))}ms`,
  }
})

let ro = null

watch(() => props.text, () => nextTick(measure))

onMounted(() => {
  nextTick(measure)
  if (typeof ResizeObserver !== 'undefined' && boxRef.value) {
    ro = new ResizeObserver(measure)
    ro.observe(boxRef.value)
  }
})

onUnmounted(() => {
  ro?.disconnect()
  ro = null
})
</script>

<template>
  <span
    ref="boxRef"
    class="auto-scroll-text"
    :style="{ maxWidth: maxWidth + 'px', '--ast-gap': gap + 'px' }"
    :title="text"
  >
    <!-- 隐藏量尺：与可见文本同字体、始终不换行，用来判断是否需要滚动 -->
    <span ref="rulerRef" class="auto-scroll-text__ruler" aria-hidden="true">{{ text }}</span>

    <span class="auto-scroll-text__track" :class="{ 'is-scrolling': overflowing }" :style="trackStyle">
      <span class="auto-scroll-text__seg">{{ text }}</span>
      <span v-if="overflowing" class="auto-scroll-text__seg" aria-hidden="true">{{ text }}</span>
    </span>
  </span>
</template>

<style scoped>
.auto-scroll-text {
  display: inline-block;
  position: relative;
  max-width: 100%;
  overflow: hidden;
  white-space: nowrap;
  vertical-align: middle;
}

/* 量尺：脱离可视区，但仍是正常布局，offsetWidth 可测 */
.auto-scroll-text__ruler {
  position: absolute;
  top: -9999px;
  left: 0;
  white-space: nowrap;
  visibility: hidden;
  pointer-events: none;
}

.auto-scroll-text__track {
  display: inline-block;
  vertical-align: middle;
}

.auto-scroll-text__track.is-scrolling {
  display: inline-flex;
  gap: var(--ast-gap, 32px);
  animation-name: auto-scroll-text-x;
  animation-timing-function: linear;
  animation-iteration-count: infinite;
}

.auto-scroll-text:hover .auto-scroll-text__track.is-scrolling {
  animation-play-state: paused;
}

@keyframes auto-scroll-text-x {
  from {
    transform: translateX(0);
  }
  to {
    transform: translateX(calc(-1 * var(--ast-distance, 0px)));
  }
}

.auto-scroll-text__seg {
  flex: none;
  white-space: nowrap;
}
</style>
