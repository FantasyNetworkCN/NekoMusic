<template>
  <div class="subpage">
    <header class="subpage__head">
      <h1 class="subpage__title">管理中心</h1>
      <p class="subpage__desc">平台业务数据统计；访问日志与安全分析见左侧「安全」</p>
    </header>

    <div v-if="activeTab === 'stats'" class="stats">
      <div class="stats__grid">
        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="music" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.totalMusic }}</span>
            <span class="stat__label">总音乐数</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="users" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.totalUsers }}</span>
            <span class="stat__label">总用户数</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="activity" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.todayDau }}</span>
            <span class="stat__label">今日活跃（DAU）</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="calendar" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.yesterdayDau }}</span>
            <span class="stat__label">昨日活跃</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="users" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.wau }}</span>
            <span class="stat__label">7 日活跃（WAU）</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="users" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ stats.mau }}</span>
            <span class="stat__label">30 日活跃（MAU）</span>
          </span>
        </NCard>

        <NCard pad="lg" class="stat">
          <span class="stat__icon"><NIcon name="trending-up" :size="22" /></span>
          <span class="stat__info">
            <span class="stat__number">{{ formatPercent(stats.stickiness) }}</span>
            <span class="stat__label">DAU / MAU 粘性</span>
          </span>
        </NCard>
      </div>

      <NCard pad="lg" class="chart">
        <h2 class="chart__title">平台数据趋势（最近 30 天）</h2>
        <div class="chart__canvas">
          <canvas ref="trendChartCanvas"></canvas>
        </div>
      </NCard>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted, onActivated, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import API_CONFIG from '@/config/apiConfig.js'
import NIcon from '@/icons/NIcon.vue'
import { NButton, NCard, NInput, NModal, NSpinner } from '@/ui'
import { PageShell, AmbientBackdrop } from '@/layouts'
import {
  Chart as ChartJS,
  LineController,
  LineElement,
  PointElement,
  CategoryScale,
  LinearScale,
  Title,
  Tooltip,
  Legend,
  Filler
} from 'chart.js'

// 注册 Chart.js 组件
ChartJS.register(
  LineController,
  LineElement,
  PointElement,
  CategoryScale,
  LinearScale,
  Title,
  Tooltip,
  Legend,
  Filler
)

const router = useRouter()
const stats = ref({
  totalMusic: 0,
  totalUsers: 0,
  todayDau: 0,
  yesterdayDau: 0,
  wau: 0,
  mau: 0,
  stickiness: 0
})

// 管理员信息
const adminInfo = ref({})
const activeTab = ref('stats')
const trendChartCanvas = ref(null)
let trendChart = null

// 切换侧边栏

// 初始化管理员信息
onMounted(() => {
  const storedToken = localStorage.getItem('userToken')
  const storedAdminInfo = localStorage.getItem('adminInfo')
  
  if (storedToken && storedAdminInfo) {
    try {
      const parsedInfo = JSON.parse(storedAdminInfo)
      adminInfo.value = parsedInfo
    } catch (e) {
      console.error('解析管理员信息失败:', e)
      router.push('/admin/login')
    }
    fetchStats()
  } else {
    // 如果没有存储的管理员信息，重定向到登录页面
    router.push('/admin/login')
  }
})

// 组件激活时（例如路由切换回来时）重新获取数据
onActivated(() => {
  const storedToken = localStorage.getItem('userToken')
  const storedAdminInfo = localStorage.getItem('adminInfo')
  
  if (storedToken && storedAdminInfo) {
    fetchStats()
  }
})

// 在组件卸载时销毁图表
onUnmounted(() => {
  if (trendChart) {
    trendChart.destroy()
  }
})

const fetchStats = async () => {
  try {
    const storedToken = localStorage.getItem('userToken')

    // 获取总体统计数据
    const statsResponse = await fetch(`${API_CONFIG.BASE_URL}/api/admin/stats`, {
      method: 'GET',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${storedToken}` // 发送实际的会话令牌进行验证
      }
    })

    const statsData = await statsResponse.json()

    if (statsResponse.ok && statsData.success) {
      const data = statsData.data || {}
      stats.value = {
        totalMusic: data.totalMusic || 0,
        totalUsers: data.totalUsers || 0,
        todayDau: data.todayDau || 0,
        yesterdayDau: data.yesterdayDau || 0,
        wau: data.wau || 0,
        mau: data.mau || 0,
        stickiness: data.stickiness || 0
      }
      renderTrendChart(data)
    } else {
      console.error('获取统计数据失败:', statsData.message)
      // 使用默认值
      stats.value = {
        totalMusic: 0,
        totalUsers: 0,
        todayDau: 0,
        yesterdayDau: 0,
        wau: 0,
        mau: 0,
        stickiness: 0
      }
      renderTrendChart({})
    }
  } catch (error) {
    console.error('获取统计数据时发生错误:', error)
    // 使用默认值
    stats.value = {
      totalMusic: 0,
      totalUsers: 0,
      todayDau: 0,
      yesterdayDau: 0,
      wau: 0,
      mau: 0,
      stickiness: 0
    }
    renderTrendChart({})
  }
}

// 渲染合并后的平台趋势图：日活与用户注册共用最近 30 天时间轴
const renderTrendChart = (data) => {
  if (trendChart) {
    trendChart.destroy()
    trendChart = null
  }

  if (!trendChartCanvas.value) {
    return
  }

  const dauTrend = Array.isArray(data.dauTrend) ? data.dauTrend : []
  let dates = dauTrend.map((item) => item.date)
  if (dates.length === 0) {
    // 后端不可用时的空图兜底；有数据时直接使用后端返回的东八区日期，避免浏览器时区偏移。
    const today = new Date()
    dates = Array.from({ length: 30 }, (_, index) => {
      const date = new Date(today)
      date.setDate(today.getDate() - (29 - index))
      const month = String(date.getMonth() + 1).padStart(2, '0')
      const day = String(date.getDate()).padStart(2, '0')
      return `${date.getFullYear()}-${month}-${day}`
    })
  }

  const dauByDate = new Map(dauTrend.map((item) => [item.date, item.count]))
  const dauCounts = dates.map((date) => dauByDate.get(date) || 0)
  const userCounts = dates.map((date) => data.userTrendData?.[date] || 0)
  const maxDau = Math.max(10, ...dauCounts)
  const maxUsers = Math.max(5, ...userCounts)

  trendChart = new ChartJS(trendChartCanvas.value.getContext('2d'), {
    type: 'line',
    data: {
      labels: dates,
      datasets: [
        {
          label: '日活用户',
          data: dauCounts,
          yAxisID: 'y',
          borderColor: '#69c8df',
          backgroundColor: 'rgba(105, 200, 223, 0.16)',
          fill: true,
          tension: 0.28,
          pointRadius: 2,
          pointBackgroundColor: '#9beaff',
          pointBorderColor: '#08131a'
        },
        {
          label: '用户注册数',
          data: userCounts,
          yAxisID: 'y1',
          borderColor: '#c7a6ff',
          backgroundColor: 'rgba(199, 166, 255, 0.12)',
          tension: 0.28,
          pointRadius: 2,
          pointBackgroundColor: '#e2d4ff',
          pointBorderColor: '#08131a'
        }
      ]
    },
    options: {
      responsive: true,
      maintainAspectRatio: false,
      interaction: {
        mode: 'index',
        intersect: false
      },
      plugins: {
        legend: {
          display: true,
          position: 'top',
          labels: {
            color: '#a6b7c4'
          }
        }
      },
      scales: {
        y: {
          beginAtZero: true,
          max: maxDau,
          grid: {
            color: 'rgba(143, 174, 198, 0.12)'
          },
          ticks: {
            color: '#a6b7c4',
            precision: 0
          },
          title: {
            display: true,
            text: '日活用户',
            color: '#a6b7c4'
          }
        },
        y1: {
          beginAtZero: true,
          max: maxUsers,
          position: 'right',
          grid: {
            drawOnChartArea: false
          },
          ticks: {
            color: '#a6b7c4',
            precision: 0
          },
          title: {
            display: true,
            text: '注册数',
            color: '#a6b7c4'
          }
        },
        x: {
          grid: {
            display: false
          },
          ticks: {
            color: '#a6b7c4',
            maxRotation: 0,
            autoSkip: true,
            maxTicksLimit: 10
          }
        }
      }
    }
  })
}

const formatPercent = (value) => `${(Number(value || 0) * 100).toFixed(1)}%`

const goTo = (path) => {
  router.push(path)
}

</script>

<style scoped>
.subpage {
  width: 100%;
}

.subpage__head {
  margin-bottom: var(--n-space-6);
}

.subpage__title {
  margin: 0 0 var(--n-space-1);
  font-size: clamp(1.25rem, 2.6vw, 1.6rem);
  font-weight: var(--n-weight-bold);
  letter-spacing: -0.02em;
  color: var(--n-text);
}

.subpage__desc {
  margin: 0;
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

/* ==================== 统计卡 ==================== */
.stats__grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: var(--n-space-5);
  margin-bottom: var(--n-space-5);
}

.stat {
  display: flex;
  align-items: center;
  gap: var(--n-space-4);
}

.stat__icon {
  display: grid;
  place-items: center;
  flex: none;
  width: 48px;
  height: 48px;
  border-radius: var(--n-radius);
  background: var(--n-accent-soft);
  color: var(--n-accent-strong);
}

.stat__info {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.stat__number {
  color: var(--n-text);
  font-size: var(--n-text-2xl);
  font-weight: var(--n-weight-bold);
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.03em;
}

.stat__label {
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}

/* ==================== 图表 ==================== */
.chart__title {
  margin: 0 0 var(--n-space-5);
  font-size: var(--n-text-md);
  font-weight: var(--n-weight-semibold);
  color: var(--n-text);
}

.chart__canvas {
  position: relative;
  width: 100%;
  min-height: 280px;
}
</style>
