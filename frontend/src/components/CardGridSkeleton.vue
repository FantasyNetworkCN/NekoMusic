<script setup>
/**
 * CardGridSkeleton —— 卡片网格骨架屏
 * ------------------------------------------------------------
 * 歌单广场、首页推荐等「封面 + 标题 + 副标题」卡片列表加载时使用。
 */
import NSkeleton from '@/ui/NSkeleton.vue'
import { computed } from 'vue'

const props = defineProps({
  /** 卡片数量 */
  count: { type: Number, default: 8 },
  /** 单卡最小宽度（px），控制每行列数 */
  minWidth: { type: Number, default: 168 },
  /** 固定列数；大于 0 时忽略 minWidth */
  columns: { type: Number, default: 0 },
  /** 封面宽高比 */
  ratio: { type: String, default: '1 / 1' },
  /** 是否显示右上角角标占位 */
  badge: { type: Boolean, default: false },
})

const gridStyle = computed(() => ({
  '--card-skeleton-min': `${props.minWidth}px`,
  gridTemplateColumns:
    props.columns > 0 ? `repeat(${props.columns}, minmax(0, 1fr))` : undefined,
}))
</script>

<template>
  <div
    class="card-skeleton"
    :style="gridStyle"
    role="status"
    aria-busy="true"
    :aria-label="$t('common.loading')"
  >
    <div v-for="i in count" :key="i" class="card-skeleton__card">
      <div class="card-skeleton__cover" :style="{ aspectRatio: ratio }">
        <NSkeleton width="100%" height="100%" :radius="0" />
        <NSkeleton v-if="badge" class="card-skeleton__badge" width="34" height="18" radius="9" />
      </div>
      <NSkeleton :width="i % 3 === 0 ? '72%' : '86%'" height="13" />
      <NSkeleton :width="i % 2 === 0 ? '44%' : '58%'" height="11" />
    </div>
    <span class="n-visually-hidden">{{ $t('common.loading') }}</span>
  </div>
</template>

<style scoped>
.card-skeleton {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(var(--card-skeleton-min, 168px), 1fr));
  gap: var(--n-space-4);
}

.card-skeleton__card {
  display: flex;
  flex-direction: column;
  gap: var(--n-space-2);
  min-width: 0;
}

.card-skeleton__cover {
  position: relative;
  width: 100%;
  overflow: hidden;
  border-radius: var(--n-radius-lg);
}

.card-skeleton__badge {
  position: absolute;
  top: 8px;
  right: 8px;
}
</style>
