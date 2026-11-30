<script setup>
/**
 * LatestView —— 最新音乐
 * ------------------------------------------------------------
 * 契约：GET /api/music/latest；播放经 usePlaybackBridge 统一入口。
 */
import { ref, onMounted } from 'vue'
import API_CONFIG from '@/config/apiConfig.js'
import { resolveMediaUrl } from '@/utils/mediaUrl.js'
import NIcon from '@/icons/NIcon.vue'
import QualityBadge from '@/components/QualityBadge.vue'
import { NButton, NCard, NSpinner } from '@/ui'
import { PageShell, AmbientBackdrop } from '@/layouts'
import { useToast } from '@/composables/useToast'
import { playTracks, playTrackInList, isCurrentMusic } from '@/composables/usePlaybackBridge'
import NowPlayingTag from '@/components/NowPlayingTag.vue'
import { coverSrcset, musicCoverUrl } from '@/utils/coverImage'
import { t, locale } from '@/i18n'

const toast = useToast()

const latestList = ref([])
const loading = ref(true)

async function fetchLatest() {
  loading.value = true
  try {
    const response = await fetch(`${API_CONFIG.BASE_URL}/api/music/latest`)
    const data = await response.json()
    if (data.success && data.data) {
      latestList.value = data.data.map((item) => ({
        ...item,
        coverUrl: musicCoverUrl(item),
      }))
    } else {
      console.error('获取最新音乐失败:', data.message)
    }
  } catch (error) {
    console.error('最新音乐请求失败:', error)
    toast.error(t('latest.loadFailed'))
  } finally {
    loading.value = false
  }
}

const toTrack = (music) => ({
  id: music.id,
  title: music.title,
  artist: music.artist,
  album: music.album,
  duration: music.duration,
  coverPath: music.coverPath || music.coverUrl,
})

function playMusic(music) {
  // 以当前列表为播放队列，保证「下一首」能接着播放
  playTrackInList(toTrack(music), latestList.value.map(toTrack))
  toast.success(t('track.playStarted', { title: music.title }))
}

function playAll() {
  if (!latestList.value.length) return
  playTracks(latestList.value.map(toTrack), 0)
  toast.success(t('track.playAllStarted', { count: latestList.value.length }))
}

async function downloadMusic(music) {
  try {
    const downloadUrl = await resolveMediaUrl(music.id)
    const response = await fetch(downloadUrl)
    if (!response.ok) throw new Error(t('track.downloadError'))
    const blob = await response.blob()
    const blobUrl = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = blobUrl
    link.download = `${music.title}-${music.artist}.mp3`
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(blobUrl)
    toast.success(t('track.downloadStarted', { title: music.title }))
  } catch (error) {
    console.error('下载失败:', error)
    toast.error(t('track.downloadFailed'))
  }
}

function handleImageError(event) {
  event.target.src = `${API_CONFIG.BASE_URL}/api/music/cover/0`
}

function formatTime(timestamp) {
  if (!timestamp) return t('latest.unknownTime')
  const date = new Date(timestamp)
  const diff = Date.now() - date

  const seconds = Math.floor(diff / 1000)
  const minutes = Math.floor(seconds / 60)
  const hours = Math.floor(minutes / 60)
  const days = Math.floor(hours / 24)

  if (seconds < 60) return t('time.justNow')
  if (minutes < 60) return t('time.minutesAgo', { count: minutes })
  if (hours < 24) return t('time.hoursAgo', { count: hours })
  if (days < 7) return t('time.daysAgo', { count: days })

  return date.toLocaleDateString(locale.value, { year: 'numeric', month: '2-digit', day: '2-digit' })
}

onMounted(fetchLatest)
</script>

<template>
  <AmbientBackdrop />

  <PageShell width="default">
    <header class="head">
      <div>
        <h1 class="head__title">{{ $t('latest.title') }}</h1>
        <p class="head__sub">{{ $t('latest.sub') }}</p>
      </div>
      <NButton
        v-if="latestList.length"
        variant="primary"
        icon="play"
        @click="playAll"
      >
        {{ $t('track.playAll') }}
      </NButton>
    </header>

    <div v-if="loading" class="state">
      <NSpinner :size="28" />
    </div>

    <NCard v-else-if="!latestList.length" pad="lg" class="empty">
      <span class="empty__icon"><NIcon name="sparkles" :size="26" /></span>
      <p class="empty__text">{{ $t('latest.empty') }}</p>
    </NCard>

    <div v-else class="list">
      <article v-for="(item, index) in latestList" :key="item.id" class="row">
        <span class="row__num">{{ index + 1 }}</span>
        <img
          :src="item.coverUrl"
          :srcset="coverSrcset(item.coverUrl)"
          sizes="56px"
          width="56"
          height="56"
          :alt="item.title"
          class="row__cover"
          loading="lazy"
          decoding="async"
          @error="handleImageError"
        />
        <button type="button" class="row__info" @click="playMusic(item)">
          <span class="row__title">
            <span class="row__title-text">{{ item.title }}</span>
            <NowPlayingTag v-if="isCurrentMusic(item.id)" />
            <QualityBadge :quality="item.maxQuality" />
          </span>
          <span class="row__artist">{{ item.artist }}</span>
          <span class="row__sub">{{ formatTime(item.createdAt) }}</span>
        </button>
        <div class="row__actions">
          <NButton
            size="sm"
            :variant="isCurrentMusic(item.id) ? 'primary' : 'secondary'"
            :icon="isCurrentMusic(item.id) ? 'volume-2' : 'play'"
            :title="isCurrentMusic(item.id) ? $t('nowPlaying.label') : $t('track.play')"
            @click="playMusic(item)"
          />
          <NButton size="sm" variant="secondary" icon="download" :title="$t('track.download')" @click="downloadMusic(item)" />
        </div>
      </article>
    </div>
  </PageShell>
</template>

<style scoped>
.head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--n-space-4);
  margin-bottom: var(--n-space-6);
}

.head__title {
  margin: 0 0 var(--n-space-1);
  font-size: clamp(1.45rem, 3vw, 1.85rem);
  font-weight: var(--n-weight-bold);
  letter-spacing: -0.03em;
}

.head__sub {
  margin: 0;
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

.state {
  display: flex;
  justify-content: center;
  padding: var(--n-space-16) 0;
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--n-space-3);
  padding: var(--n-space-12) var(--n-space-6);
  text-align: center;
}

.empty__icon {
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  border-radius: var(--n-radius);
  background: var(--n-accent-soft);
  color: var(--n-accent-strong);
}

.empty__text {
  margin: 0;
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

.list {
  display: flex;
  flex-direction: column;
  gap: var(--n-space-2);
}

.row {
  display: flex;
  align-items: center;
  gap: var(--n-space-4);
  padding: var(--n-space-3) var(--n-space-4);
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-lg);
  background: var(--n-surface);
  transition: border-color var(--n-duration-fast) var(--n-ease), background var(--n-duration-fast) var(--n-ease);
}

@media (hover: hover) {
  .row:hover {
    border-color: var(--n-line-strong);
    background: var(--n-surface-hover);
  }
}

.row__num {
  flex: none;
  width: 34px;
  text-align: center;
  color: var(--n-text-faint);
  font-size: var(--n-text-lg);
  font-weight: var(--n-weight-bold);
  font-variant-numeric: tabular-nums;
}

.row__cover {
  width: 56px;
  height: 56px;
  object-fit: cover;
  border-radius: var(--n-radius-sm);
  border: 1px solid var(--n-line-subtle);
  flex: none;
}

.row__info {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-width: 0;
  text-align: left;
}

.row__title {
  display: flex;
  align-items: center;
  gap: var(--n-space-1);
  min-width: 0;
  color: var(--n-text);
  font-size: var(--n-text-base);
  font-weight: var(--n-weight-semibold);
}

.row__title-text {
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.row__artist {
  color: var(--n-accent-strong);
  font-size: var(--n-text-sm);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.row__sub {
  color: var(--n-text-faint);
  font-size: var(--n-text-xs);
}

.row__actions {
  display: flex;
  gap: var(--n-space-2);
  flex: none;
}

@media (max-width: 560px) {
  .row {
    flex-wrap: wrap;
  }

  .row__actions {
    width: 100%;
    justify-content: flex-end;
  }
}
</style>
