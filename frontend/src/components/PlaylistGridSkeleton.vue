<script setup>
/**
 * PlaylistGridSkeleton —— 首页推荐歌单骨架屏
 * ------------------------------------------------------------
 * 与首页真实歌单卡一一对应：四宫格封面、左上角来源角标、
 * 标题一行 + 简介两行，列数与 `.playlist-grid` 保持一致（5 / 3 / 2）。
 */
import NSkeleton from '@/ui/NSkeleton.vue'

defineProps({
  count: { type: Number, default: 5 },
})
</script>

<template>
  <div
    class="playlist-skeleton"
    role="status"
    aria-busy="true"
    :aria-label="$t('common.loading')"
  >
    <div v-for="i in count" :key="i" class="playlist-skeleton__card">
      <div class="playlist-skeleton__art">
        <div class="playlist-skeleton__mosaic">
          <NSkeleton v-for="t in 4" :key="t" width="100%" height="100%" :radius="0" />
        </div>
        <NSkeleton class="playlist-skeleton__badge" width="56" height="18" radius="8" />
      </div>
      <div class="playlist-skeleton__body">
        <NSkeleton :width="i % 2 ? '78%' : '64%'" height="21" />
        <NSkeleton width="100%" height="17" />
        <NSkeleton :width="i % 3 ? '72%' : '58%'" height="17" />
      </div>
    </div>
    <span class="n-visually-hidden">{{ $t('common.loading') }}</span>
  </div>
</template>

<style scoped>
.playlist-skeleton {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: var(--n-space-4);
}

.playlist-skeleton__card {
  min-width: 0;
  overflow: hidden;
}

.playlist-skeleton__art {
  position: relative;
  aspect-ratio: 1 / 1;
  overflow: hidden;
  border-radius: var(--n-radius-lg);
  background: var(--n-surface-soft);
}

.playlist-skeleton__mosaic {
  display: grid;
  grid-template-columns: 1fr 1fr;
  grid-template-rows: 1fr 1fr;
  gap: 2px;
  width: 100%;
  height: 100%;
}

.playlist-skeleton__mosaic :deep(.n-skeleton) {
  border-radius: 0;
}

.playlist-skeleton__badge {
  position: absolute;
  top: var(--n-space-2);
  left: var(--n-space-2);
}

.playlist-skeleton__body {
  display: flex;
  flex-direction: column;
  gap: var(--n-space-2);
  padding: 12px 12px 0;
}

@media (max-width: 900px) {
  .playlist-skeleton {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 560px) {
  .playlist-skeleton {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--n-space-3);
  }
}
</style>
