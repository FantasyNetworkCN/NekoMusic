<script setup>
/**
 * TrackListSkeleton —— 曲目列表骨架屏
 * ------------------------------------------------------------
 * 排行 / 最新 / 收藏 / 搜索 / 歌单详情等列表页共用：按真实行结构摆出
 * 序号、封面、三行文本与右侧操作占位，加载完成前不出现任何转圈。
 */
import NSkeleton from '@/ui/NSkeleton.vue'

defineProps({
  /** 占位行数 */
  rows: { type: Number, default: 8 },
  /** 是否显示左侧序号 */
  showIndex: { type: Boolean, default: false },
  /** 封面尺寸 */
  cover: { type: Number, default: 56 },
  /** 右侧操作按钮占位个数 */
  actions: { type: Number, default: 2 },
  /** 图标按钮（30px 方形）；否则按文案按钮宽度占位 */
  iconActions: { type: Boolean, default: false },
  /** 文案按钮宽度（px），按顺序取用，缺省 64 */
  actionWidths: { type: Array, default: () => [] },
  /** 是否显示时长占位（歌单详情） */
  showDuration: { type: Boolean, default: false },
  /** 紧凑行（歌单详情） */
  dense: { type: Boolean, default: false },
})

const TITLE_WIDTHS = ['52%', '38%', '61%', '45%', '34%', '57%']
const SUB_WIDTHS = ['26%', '18%', '31%', '22%', '15%', '28%']
</script>

<template>
  <div
    class="track-skeleton"
    :class="{ 'track-skeleton--dense': dense }"
    role="status"
    aria-busy="true"
    :aria-label="$t('common.loading')"
  >
    <div v-for="i in rows" :key="i" class="track-skeleton__row">
      <span v-if="showIndex" class="track-skeleton__index">
        <NSkeleton width="18" height="18" radius="4" />
      </span>
      <NSkeleton :width="cover" :height="cover" :radius="dense ? 8 : 10" />
      <div class="track-skeleton__info">
        <NSkeleton :width="TITLE_WIDTHS[(i - 1) % TITLE_WIDTHS.length]" height="14" />
        <NSkeleton :width="SUB_WIDTHS[(i - 1) % SUB_WIDTHS.length]" height="12" />
        <NSkeleton v-if="!dense" width="20%" height="10" />
      </div>
      <NSkeleton v-if="showDuration" width="36" height="12" />
      <div v-if="actions > 0" class="track-skeleton__actions">
        <NSkeleton
          v-for="a in actions"
          :key="a"
          :width="iconActions ? 38 : (actionWidths[a - 1] || 64)"
          height="30"
          radius="var(--n-radius-control)"
        />
      </div>
    </div>
    <span class="n-visually-hidden">{{ $t('common.loading') }}</span>
  </div>
</template>

<style scoped>
.track-skeleton {
  display: flex;
  flex-direction: column;
  gap: var(--n-space-2);
}

.track-skeleton__row {
  display: flex;
  align-items: center;
  gap: var(--n-space-4);
  padding: var(--n-space-3) var(--n-space-4);
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-lg);
  background: var(--n-surface);
}

.track-skeleton--dense .track-skeleton__row {
  padding: var(--n-space-2) var(--n-space-3);
}

.track-skeleton__index {
  width: 40px;
  display: flex;
  justify-content: center;
}

.track-skeleton__info {
  display: flex;
  flex-direction: column;
  gap: 6px;
  flex: 1;
  min-width: 0;
}

.track-skeleton__actions {
  display: flex;
  gap: var(--n-space-2);
  flex: none;
}

@media (max-width: 560px) {
  .track-skeleton__row {
    gap: var(--n-space-3);
  }

  .track-skeleton__actions {
    display: none;
  }
}
</style>
