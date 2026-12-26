<script setup>
// 单曲、歌单、艺人及专辑独立请求。分组详情和列表续查沿用当前播放权限。
import SearchText from '@/components/SearchText.vue'
import { versions } from '@/utils/searchDisplay.js'
import { ref, onMounted, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import API_CONFIG from '@/config/apiConfig.js'
import { resolveMediaUrl } from '@/utils/mediaUrl.js'
import NIcon from '@/icons/NIcon.vue'
import QualityBadge from '@/components/QualityBadge.vue'
import { NButton, NCard, NSkeleton } from '@/ui'
import { PageShell, AmbientBackdrop } from '@/layouts'
import { useSearchResults } from '@/composables/useSearchResults'
import { useToast } from '@/composables/useToast'
import { playTrack, playTracks, isCurrentMusic } from '@/composables/usePlaybackBridge'
import NowPlayingTag from '@/components/NowPlayingTag.vue'
import { t } from '@/i18n'
import { musicCoverUrl } from '@/utils/coverImage'

const toast = useToast()
const route = useRoute()
const router = useRouter()

const getToken = () => localStorage.getItem('userToken')
const favoriteMusicIds = ref(new Set())

/**
 * 查询词来源：?q= 查询串。
 *  - 走查询串的原因：路径形式下 encodeURIComponent 会把查询词里的 / 编成 %2F，
 *    Jetty 视为「歧义路径分隔符」直接返回 400，请求根本到不了前端。
 *  - vue-router 已对参数解码，这里不能再 decodeURIComponent（查询词含 % 会抛错）。
 */
const searchQuery = computed(() => {
  const raw = route.query.q
  const value = Array.isArray(raw) ? raw[0] : raw
  return typeof value === 'string' ? value.trim() : ''
})

const {
  musicResults, playlistResults, tab, pages, current, selectedGroup,
  selectTab, openGroup, retry, retryAll, loadMore,
  hasAnyResults, searchLoading, searchFailed,
} = useSearchResults(searchQuery, getToken)

const expanded = ref(new Set())
watch(searchQuery, () => expanded.value.clear())
function toggleVersions(key) {
  if (expanded.value.has(key)) expanded.value.delete(key)
  else expanded.value.add(key)
}
const grouped = computed(() => versions(musicResults.value))
const visibleRows = computed(() => {
  if (selectedGroup.value) return current.value.rows.map(result => ({ result }))
  return grouped.value.flatMap(group => {
    const others = expanded.value.has(group.key)
      ? group.rows.filter(row => row.id !== group.primary.id).map(result => ({ result, alternate: true }))
      : []
    return [{ result: group.primary, group }, ...others]
  })
})
const queue = computed(() => visibleRows.value.map(row => row.result))
function durationText(seconds) {
  if (!seconds) return ''
  return Math.floor(seconds / 60) + ':' + String(Math.floor(seconds % 60)).padStart(2, '0')
}
const tabs = computed(() => [
  { key: 'tracks', label: t('search.tabTracks'), icon: 'music', count: musicResults.value.length },
  { key: 'playlists', label: t('search.tabPlaylists'), icon: 'list-music', count: playlistResults.value.length },
  { key: 'artist', label: t('search.tabArtist'), icon: 'mic-2', count: pages.artist.rows.length },
  { key: 'albums', label: t('search.albums'), icon: 'music', count: pages.albums.rows.length },
])

const goPlaylist = (pl) => router.push(`/playlist/${pl.id}`)

const playlistCoverUrl = (pl) => {
  const u = pl.firstMusicCover
  if (!u) return `${API_CONFIG.BASE_URL}/api/music/cover/0`
  if (typeof u === 'string' && u.startsWith('http')) return u
  const path = typeof u === 'string' && u.startsWith('/') ? u : `/${u}`
  return `${API_CONFIG.BASE_URL}${path}`
}

const trackCoverUrl = (m) => {
  return musicCoverUrl(m)
}

/** 播放器只认识这些字段，顺便把搜索结果/艺人结果的差异抹平 */
const toTrack = (m) => ({
  id: m.id,
  title: m.title,
  artist: m.artist,
  album: m.album ?? '',
  duration: m.duration ?? 0,
  coverPath: m.coverPath,
  playable: m.playable !== false,
})

/**
 * 从「当前这份列表」起播。
 * ------------------------------------------------------------
 * 关键：把整份列表作为播放队列，并从被点的位置开始。这样：
 *  - 点歌曲就是「播放」而不是跳转（不再自动打开播放页）；
 *  - 上一首 / 下一首 能在搜索结果里正常前后切换。
 * 之前只把单曲塞进队列并跳播放页，导致页面看着在播、实际没起播，自然「无法下一首」。
 */
function playFromResult(result, list) {
  if (result?.playable === false) {
    toast.error(t('player.notPlayable'))
    return
  }
  const tracks = (Array.isArray(list) ? list : []).filter((item) => item?.playable !== false)
  if (!tracks.length) {
    playTrack(toTrack(result))
    return
  }
  const index = tracks.findIndex((item) => String(item?.id) === String(result?.id))
  playTracks(tracks.map(toTrack), index >= 0 ? index : 0)
}

function mapContentTypeToExtension(contentType) {
  const type = contentType.toLowerCase()
  if (type.includes('flac')) return 'flac'
  if (type.includes('wav')) return 'wav'
  if (type.includes('ogg')) return 'ogg'
  if (type.includes('aac')) return 'aac'
  if (type.includes('m4a') || type.includes('mp4')) return 'm4a'
  if (type.includes('wma')) return 'wma'
  if (type.includes('ape')) return 'ape'
  if (type.includes('mpeg') || type.includes('mp3')) return 'mp3'
  return 'mp3'
}

async function downloadMusic(result) {
  if (result?.playable === false) {
    toast.error(t('player.notPlayable'))
    return
  }
  try {
    const mediaUrl = await resolveMediaUrl(result.id)
    const response = await fetch(mediaUrl)
    const blob = await response.blob()
    const contentType = response.headers.get('Content-Type') || 'audio/mpeg'
    const extension = mapContentTypeToExtension(contentType)

    const url = window.URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = result.filename || `${result.title}.${extension}`
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    window.URL.revokeObjectURL(url)
  } catch (error) {
    console.error('下载音乐失败:', error)
    toast.error(t('track.downloadFailed'))
  }
}

const isLoggedIn = () => !!getToken()
const isFavorite = (musicId) => favoriteMusicIds.value.has(musicId)

async function toggleFavorite(result) {
  if (!isLoggedIn()) {
    toast.error(t('common.needLogin'))
    return
  }
  const token = getToken()

  if (isFavorite(result.id)) {
    try {
      const response = await fetch(`${API_CONFIG.BASE_URL}/api/user/favorites/${result.id}`, {
        method: 'DELETE',
        headers: { Authorization: token },
      })
      const data = await response.json()
      if (data.success) {
        favoriteMusicIds.value.delete(result.id)
        toast.success(t('player.unfavoriteSuccess'))
      } else {
        toast.error(t('player.unfavoriteFailed') + ': ' + data.message)
      }
    } catch (error) {
      console.error('取消收藏失败:', error)
      toast.error(t('player.unfavoriteFailed'))
    }
  } else {
    try {
      const response = await fetch(`${API_CONFIG.BASE_URL}/api/user/favorites`, {
        method: 'POST',
        headers: { Authorization: token, 'Content-Type': 'application/json' },
        body: JSON.stringify({ musicId: result.id }),
      })
      const data = await response.json()
      if (data.success) {
        favoriteMusicIds.value.add(result.id)
        toast.success(t('player.favoriteSuccess'))
      } else {
        toast.error(t('player.favoriteFailed') + ': ' + data.message)
      }
    } catch (error) {
      console.error('收藏失败:', error)
      toast.error(t('player.favoriteFailed'))
    }
  }
}

async function fetchFavorites() {
  if (!isLoggedIn()) return
  try {
    const response = await fetch(`${API_CONFIG.BASE_URL}/api/user/favorites`, {
      method: 'GET',
      headers: { Authorization: getToken() },
    })
    const data = await response.json()
    if (data.success) {
      favoriteMusicIds.value = new Set(data.favorites.map((m) => m.id))
    }
  } catch (error) {
    console.error('获取收藏列表失败:', error)
  }
}

function handleImageError(event) {
  event.target.src = `${API_CONFIG.BASE_URL}/api/music/cover/0`
}

onMounted(fetchFavorites)
</script>

<template>
  <AmbientBackdrop />

  <PageShell width="default">
    <!-- 页头 -->
    <header class="head">
      <h1 class="head__title">{{ searchQuery || $t('search.title') }}</h1>
      <p class="head__sub">
        <template v-if="searchQuery">{{ $t('search.keywordLabel', { q: searchQuery }) }}</template>
        <template v-else>{{ $t('search.hint') }}</template>
      </p>
    </header>

    <!-- 加载：与真实结果页一致（标签栏 + 单曲行） -->
    <div
      v-if="searchQuery && searchLoading"
      role="status"
      aria-busy="true"
      :aria-label="$t('search.searching')"
    >
      <div class="tabs" aria-hidden="true">
        <span v-for="i in 4" :key="i" class="tabs__btn search-skeleton__tab">
          <NSkeleton width="16" height="16" radius="4" />
          <NSkeleton :width="i === 1 ? 40 : 32" height="12" />
          <NSkeleton width="20" height="20" radius="6" />
        </span>
      </div>
      <div class="list" aria-hidden="true">
        <article v-for="i in 6" :key="i" class="row">
          <NSkeleton width="48" height="48" radius="var(--n-radius-sm)" />
          <div class="row__info search-skeleton__info">
            <NSkeleton :width="i % 2 ? '46%' : '38%'" height="24" />
            <NSkeleton :width="i % 3 ? '30%' : '24%'" height="21" />
            <NSkeleton :width="i % 2 ? '52%' : '42%'" height="19" />
          </div>
          <div class="row__actions">
            <NSkeleton
              v-for="a in 3"
              :key="a"
              width="38"
              height="30"
              radius="var(--n-radius-control)"
            />
          </div>
        </article>
      </div>
      <span class="n-visually-hidden">{{ $t('search.searching') }}</span>
    </div>

    <!-- 未输入关键词 -->
    <NCard v-else-if="!searchQuery" pad="lg" class="empty">
      <span class="empty__icon"><NIcon name="search" :size="28" /></span>
      <h2 class="empty__title">{{ $t('search.emptyTitle') }}</h2>
      <p class="empty__text">{{ $t('search.emptyText') }}</p>
    </NCard>

    <NCard v-else-if="searchFailed" pad="lg" class="empty">
      <h2 class="empty__title">{{ $t('search.failed') }}</h2>
      <NButton @click="retryAll">{{ $t('search.retry') }}</NButton>
    </NCard>

    <!-- 无结果 -->
    <NCard v-else-if="!hasAnyResults" pad="lg" class="empty">
      <span class="empty__icon"><NIcon name="search-x" :size="28" /></span>
      <h2 class="empty__title">{{ $t('search.notFoundTitle') }}</h2>
      <p class="empty__text">{{ $t('search.notFoundText', { q: searchQuery }) }}</p>
      <p class="empty__hint">
        {{ $t('search.contactLead') }}
        <a href="mailto:support@nekocore.cn">support@nekocore.cn</a>
      </p>
    </NCard>

    <!-- 结果 -->
    <template v-else>
      <div class="tabs" role="tablist" :aria-label="$t('search.tabsAria')">
        <button
          v-for="t in tabs"
          :key="t.key"
          type="button"
          role="tab"
          class="tabs__btn"
          :class="{ 'tabs__btn--active': tab === t.key }"
          :aria-selected="tab === t.key"
          @click="selectTab(t.key)"
        >
          <NIcon :name="t.icon" :size="16" />
          <span>{{ t.label }}</span>
          <span class="tabs__count">{{ t.count }}{{ pages[t.key].next != null && t.key !== 'tracks' ? '+' : '' }}</span>
        </button>
      </div>

      <NButton v-if="selectedGroup" variant="secondary" @click="selectTab(tab)">
        ← {{ selectedGroup.name }} {{ selectedGroup.artist }}
      </NButton>
      <p v-if="current.busy && !current.rows.length" class="list__empty" role="status">{{ $t('common.loading') }}</p>
      <p v-else-if="current.failed && !current.rows.length" class="list__empty">
        {{ $t('search.failed') }} <NButton @click="retry">{{ $t('search.retry') }}</NButton>
      </p>
      <div v-else-if="tab === 'tracks' || selectedGroup" class="list">
        <p v-if="!current.rows.length" class="list__empty">{{ $t('search.noTracks') }}</p>
        <article
          v-for="{ result, group, alternate } in visibleRows"
          v-else
          :key="'m-' + result.id"
          class="row"
          :class="{ 'row--disabled': result.playable === false }"
        >
          <img
            :src="trackCoverUrl(result)"
            :alt="result.title"
            class="row__cover"
            loading="lazy"
            decoding="async"
            @error="handleImageError"
          />
          <button
            type="button"
            class="row__info"
            :aria-label="$t('home.playAria', { title: result.title })"
            @click="playFromResult(result, queue)"
          >
            <span class="row__title">
              <SearchText class="row__title-text" :text="result.title" :query="searchQuery" :initials="result.matchKind === 'initials'" />
              <NowPlayingTag v-if="isCurrentMusic(result.id)" />
              <QualityBadge :quality="result.maxQuality" />
              <span v-if="result.playable === false" class="row__restricted">{{ $t('player.notPlayable') }}</span>
              <NIcon v-if="result.lrc" name="file-text" :size="13" class="row__lyric" />
            </span>
            <span class="row__meta">{{ result.artist }}</span>
            <span class="row__sub">{{ result.album || $t('common.unknownAlbum') }}</span>
            <span v-if="result.matchKind" class="match-kind">{{ $t('search.reason.' + result.matchKind) }}</span>
            <SearchText v-if="result.excerpt" class="excerpt" :text="result.excerpt" :query="searchQuery" />
            <span v-if="alternate || group?.rows.length > 1" class="row__sub">#{{ result.id }} · {{ durationText(result.duration) }}</span>
          </button>
          <NButton v-if="group?.rows.length > 1" size="sm" variant="secondary"
            :aria-expanded="expanded.has(group.key)" @click="toggleVersions(group.key)">
            {{ expanded.has(group.key) ? $t('search.collapse') : $t('search.versions', { count: group.rows.length }) }}
          </NButton>
          <div class="row__actions">
            <NButton
              size="sm"
              :variant="isCurrentMusic(result.id) ? 'primary' : 'secondary'"
              :icon="isCurrentMusic(result.id) ? 'volume-2' : 'play'"
              :title="isCurrentMusic(result.id) ? $t('nowPlaying.label') : $t('track.play')"
              @click="playFromResult(result, queue)"
            />
            <NButton
              size="sm"
              :variant="isFavorite(result.id) ? 'primary' : 'secondary'"
              icon="heart"
              :title="isFavorite(result.id) ? $t('track.unfavorite') : $t('track.favorite')"
              @click="toggleFavorite(result)"
            />
            <NButton size="sm" variant="secondary" icon="download" :title="$t('track.download')" @click="downloadMusic(result)" />
          </div>
        </article>
      </div>

      <!-- 歌单 -->
      <div v-else-if="tab === 'playlists'" class="list">
        <p v-if="!playlistResults.length" class="list__empty">{{ $t('search.noPlaylists') }}</p>
        <article v-for="pl in playlistResults" v-else :key="'p-' + pl.id" class="row">
          <img
            :src="playlistCoverUrl(pl)"
            :alt="pl.name"
            class="row__cover"
            loading="lazy"
            decoding="async"
            @error="handleImageError"
          />
          <button type="button" class="row__info" @click="goPlaylist(pl)">
            <span class="row__title">
              <span class="row__title-text">{{ pl.name }}</span>
            </span>
            <span class="row__meta">{{ $t('track.songCount', { count: pl.musicCount ?? 0 }) }}</span>
            <span class="row__sub">{{ pl.description || $t('track.noDescription') }}</span>
          </button>
          <div class="row__actions">
            <NButton size="sm" variant="secondary" icon="arrow-right" @click="goPlaylist(pl)">{{ $t('track.open') }}</NButton>
          </div>
        </article>
      </div>

      <!-- 艺人 -->
      <div v-else class="list">
        <p v-if="!current.rows.length" class="list__empty">{{ $t(tab === 'albums' ? 'search.noAlbums' : 'search.noArtists') }}</p>
        <article v-for="item in current.rows" :key="JSON.stringify([item.name, item.artist])" class="row">
          <button type="button" class="row__info" @click="openGroup(item)">
            <SearchText class="row__title" :text="item.name" :query="searchQuery" />
            <span v-if="item.artist" class="row__meta">{{ item.artist }}</span>
            <span class="row__sub">{{ $t('track.songCount', { count: item.musicCount }) }}</span>
          </button>
          <NButton variant="secondary" size="sm" @click="openGroup(item)">{{ $t('track.open') }}</NButton>
        </article>
      </div>
      <div v-if="current.next != null" class="more">
        <span v-if="tab === 'tracks'">{{ $t('search.continuation') }}</span>
        <span v-if="current.failed" role="status">{{ $t('search.failed') }}</span>
        <NButton :disabled="current.busy" @click="loadMore">
          {{ $t(current.busy ? 'common.loading' : current.failed ? 'search.retry' : 'search.more') }}
        </NButton>
      </div>
    </template>
  </PageShell>
</template>

<style scoped>
.match-kind { color: var(--n-accent-strong); font-size: var(--n-text-xs); }
.excerpt { color: var(--n-text-muted); overflow-wrap: anywhere; font-size: var(--n-text-sm); }
.more { display: flex; flex-wrap: wrap; gap: var(--n-space-2); justify-content: center;
  align-items: center; margin-block: var(--n-space-4); font-size: var(--n-text-sm); }

.head {
  margin-bottom: var(--n-space-6);
}

.head__title {
  margin: 0 0 var(--n-space-1);
  font-size: clamp(1.5rem, 3vw, 1.9rem);
  font-weight: var(--n-weight-bold);
  letter-spacing: -0.03em;
  overflow-wrap: anywhere;
}

.head__sub {
  margin: 0;
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

/* ===== 状态 ===== */
.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: var(--n-space-3);
  padding: var(--n-space-12) var(--n-space-6);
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

.empty__title {
  margin: 0;
  font-size: var(--n-text-lg);
  font-weight: var(--n-weight-semibold);
}

.empty__text {
  margin: 0;
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

.empty__hint {
  margin: 0;
  color: var(--n-text-faint);
  font-size: var(--n-text-sm);
}

/* ===== 标签页 ===== */
.tabs {
  display: flex;
  gap: var(--n-space-1);
  padding: 4px;
  margin-bottom: var(--n-space-5);
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-control);
  background: var(--n-surface-soft);
  overflow-x: auto;
}

/* 手机竖屏：改为均分收缩，避免出现「不易发现的横向滚动」 */
@media (max-width: 560px) {
  .tabs {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .tabs__btn {
    flex: 1 1 0;
    min-width: 0;
    justify-content: center;
    padding-inline: var(--n-space-2);
  }

  .tabs__count {
    display: none;
  }
}

.tabs__btn {
  display: inline-flex;
  align-items: center;
  gap: var(--n-space-2);
  flex: 1 1 auto;
  justify-content: center;
  padding: 9px var(--n-space-4);
  border-radius: var(--n-radius-xs);
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
  font-weight: var(--n-weight-semibold);
  white-space: nowrap;
  transition: background var(--n-duration-fast) var(--n-ease), color var(--n-duration-fast) var(--n-ease);
}

@media (hover: hover) {
  .tabs__btn:hover {
    color: var(--n-text);
  }
}

.tabs__btn--active {
  background: var(--n-accent-soft);
  color: var(--n-accent-strong);
}

.search-skeleton__tab {
  cursor: default;
}

.search-skeleton__info {
  gap: 2px;
}

.tabs__count {
  display: inline-grid;
  place-items: center;
  min-width: 20px;
  height: 20px;
  padding: 0 6px;
  border-radius: var(--n-radius-xs);
  background: rgba(120, 220, 232, 0.12);
  font-size: var(--n-text-xs);
  font-variant-numeric: tabular-nums;
}

.tabs__btn--active .tabs__count {
  background: rgba(95, 208, 224, 0.22);
}

/* ===== 列表 ===== */
.list {
  display: flex;
  flex-direction: column;
  gap: var(--n-space-2);
}

.list__empty {
  margin: 0;
  padding: var(--n-space-10) 0;
  text-align: center;
  color: var(--n-text-faint);
  font-size: var(--n-text-sm);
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

.row__cover {
  width: 48px;
  height: 48px;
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
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.row__lyric {
  flex: none;
  color: var(--n-accent);
}

.row--disabled {
  opacity: 0.55;
}

.row--disabled .row__cover {
  filter: grayscale(1);
}

.row__restricted {
  flex: none;
  color: var(--n-warning);
  font-size: var(--n-text-xs);
  font-weight: var(--n-weight-medium);
}

.row__meta {
  color: var(--n-accent-strong);
  font-size: var(--n-text-sm);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.row__sub {
  color: var(--n-text-faint);
  font-size: var(--n-text-xs);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.row__actions {
  display: flex;
  gap: var(--n-space-2);
  flex: none;
}

/* ===== 艺人 ===== */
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
