<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import EChart from '@/components/EChart.vue'
import {
  fetchConcentration,
  fetchSupplierScore,
  fetchBuyerProfile,
  fetchRelationRisk,
} from '@/api/graphApi'

// —— 集中度风险 ——
const concMaterial = ref('冷轧钢板')
const concentration = ref(null)
const concLoading = ref(false)
const concError = ref('')
const concNoData = ref(false)
const concSearchedTerm = ref('')

// —— 供应商综合评分 ——
const scoreSupplierId = ref('')
const score = ref(null)
const scoreLoading = ref(false)
const scoreError = ref('')

// —— 采购员画像 ——
const profileUserId = ref('')
const profile = ref(null)
const profileLoading = ref(false)
const profileError = ref('')

// —— 关联风险 ——
const riskSupplierId = ref('')
const risk = ref([])
const riskLoading = ref(false)
const riskError = ref('')

async function loadConcentration() {
  const keyword = concMaterial.value.trim()
  if (!keyword) {
    concError.value = '请输入具体物料名称，例如：冷轧钢板、STM32单片机、光纤跳线。'
    concentration.value = null
    concNoData.value = false
    return
  }
  concLoading.value = true
  concError.value = ''
  concNoData.value = false
  concSearchedTerm.value = keyword
  concentration.value = null
  try {
    const list = await fetchConcentration(keyword)
    if (Array.isArray(list) && list.length) {
      concentration.value = list[0]
    } else {
      concNoData.value = true
    }
  } catch (e) {
    concError.value = e.message || '加载失败'
    concentration.value = null
  } finally {
    concLoading.value = false
  }
}

async function loadScore() {
  if (!scoreSupplierId.value.trim()) return
  scoreLoading.value = true
  scoreError.value = ''
  try {
    score.value = await fetchSupplierScore(Number(scoreSupplierId.value.trim()))
  } catch (e) {
    scoreError.value = e.message || '加载失败'
    score.value = null
  } finally {
    scoreLoading.value = false
  }
}

async function loadProfile() {
  if (!profileUserId.value.trim()) return
  profileLoading.value = true
  profileError.value = ''
  try {
    profile.value = await fetchBuyerProfile(Number(profileUserId.value.trim()))
  } catch (e) {
    profileError.value = e.message || '加载失败'
    profile.value = null
  } finally {
    profileLoading.value = false
  }
}

async function loadRisk() {
  if (!riskSupplierId.value.trim()) return
  riskLoading.value = true
  riskError.value = ''
  try {
    risk.value = await fetchRelationRisk(Number(riskSupplierId.value.trim()), 3)
  } catch (e) {
    riskError.value = e.message || '加载失败'
    risk.value = []
  } finally {
    riskLoading.value = false
  }
}

// —— 图表配置 ——

function hhiColor(hhi) {
  if (hhi > 0.25) return '#d45d6e'
  if (hhi > 0.15) return '#d49a2b'
  return '#2f9e75'
}

const concentrationOption = computed(() => {
  if (!concentration.value) return {}
  const hhi = concentration.value.hhi
  return {
    backgroundColor: 'transparent',
    series: [
      {
        type: 'gauge',
        min: 0,
        max: 1,
        startAngle: 210,
        endAngle: -30,
        radius: '95%',
        axisLine: {
          lineStyle: {
            width: 14,
            color: [
              [0.15, '#2f9e75'],
              [0.25, '#d49a2b'],
              [1, '#d45d6e'],
            ],
          },
        },
        pointer: { show: false },
        axisTick: { show: false },
        splitLine: { show: false },
        axisLabel: { show: false },
        detail: {
          valueAnimation: true,
          fontSize: 30,
          color: hhiColor(hhi),
          formatter: (v) => (v * 100).toFixed(1) + '%',
          offsetCenter: [0, '0%'],
        },
        data: [{ value: hhi, name: 'HHI' }],
      },
    ],
  }
})

const scoreOption = computed(() => {
  if (!score.value || !score.value.dimensions) return {}
  const dims = score.value.dimensions
  return {
    backgroundColor: 'transparent',
    radar: {
      indicator: dims.map((d) => ({ name: d.name, max: 100 })),
      radius: '62%',
      splitNumber: 4,
      axisName: { color: '#62716b' },
      splitLine: { lineStyle: { color: 'rgba(27,48,41,0.12)' } },
      splitArea: {
        areaStyle: {
          color: ['rgba(15,118,110,0.03)', 'rgba(15,118,110,0.07)'],
        },
      },
      axisLine: { lineStyle: { color: 'rgba(27,48,41,0.12)' } },
    },
    series: [
      {
        type: 'radar',
        data: [
          {
            value: dims.map((d) => d.score),
            name: score.value.supplierName || '供应商',
            areaStyle: { color: 'rgba(15,118,110,0.16)' },
            lineStyle: { color: '#0f766e', width: 2 },
            itemStyle: { color: '#0f766e' },
          },
        ],
      },
    ],
  }
})

const categoryOption = computed(() => {
  if (!profile.value || !profile.value.categoryCoverage) return {}
  return {
    backgroundColor: 'transparent',
    color: ['#0f766e', '#d97706', '#2f9e75', '#7c6f9a', '#c24155', '#4c8aa8'],
    tooltip: {
      trigger: 'item',
      backgroundColor: '#ffffff',
      borderColor: 'rgba(27,48,41,0.12)',
      textStyle: { color: '#1d2b26' },
      formatter: '{b}<br/>{c} 笔（{d}%）',
    },
    legend: { show: false },
    series: [
      {
        type: 'pie',
        radius: ['48%', '74%'],
        center: ['50%', '50%'],
        data: profile.value.categoryCoverage.map((c) => ({
          name: c.material,
          value: c.count,
        })),
        label: { show: false },
        labelLine: { show: false },
        itemStyle: { borderColor: '#ffffff', borderWidth: 2 },
        emphasis: {
          scale: true,
          scaleSize: 6,
          itemStyle: { borderColor: '#ffffff', borderWidth: 3 },
        },
      },
    ],
  }
})

const bargainingOption = computed(() => {
  if (!profile.value || !profile.value.bargaining) return {}
  const b = profile.value.bargaining
  return {
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      backgroundColor: '#ffffff',
      borderColor: 'rgba(27,48,41,0.12)',
      textStyle: { color: '#1d2b26' },
    },
    legend: { show: false },
    grid: { left: 20, right: 20, top: 20, bottom: 20 },
    xAxis: {
      type: 'category',
      data: b.map((x) => x.materialName),
      axisLabel: { show: false },
      axisTick: { show: false },
      axisLine: { lineStyle: { color: 'rgba(27,48,41,0.12)' } },
    },
    yAxis: {
      type: 'value',
      axisLabel: { show: false },
      splitLine: { lineStyle: { color: 'rgba(27,48,41,0.10)' } },
    },
    series: [
      {
        name: '我的采购价',
        type: 'bar',
        barMaxWidth: 26,
        data: b.map((x) => x.myPrice),
        itemStyle: { color: '#0f766e', borderRadius: [4, 4, 0, 0] },
      },
      {
        name: '市场均价',
        type: 'bar',
        barMaxWidth: 26,
        data: b.map((x) => x.marketPrice),
        itemStyle: { color: '#d97706', borderRadius: [4, 4, 0, 0] },
      },
    ],
  }
})

onMounted(() => {
  loadConcentration()
})
</script>

<template>
  <div class="page analytics">
    <section class="panel">
      <div class="panel-head">
        <div>
          <h1>供应链智能分析</h1>
          <p class="lead">基于 Neo4j 知识图谱的集中度风险、供应商评分与采购画像</p>
        </div>
      </div>
    </section>

    <div class="grid">
      <!-- 集中度风险 -->
      <section class="panel card">
        <div class="panel-head">
          <div>
            <h1>供应链集中度风险</h1>
            <p class="lead">赫芬达尔指数（HHI）</p>
          </div>
        </div>
        <div class="search-bar">
          <div class="search-field">
            <label>具体物料名称</label>
            <input v-model="concMaterial" placeholder="如：冷轧钢板、STM32单片机、光纤跳线" @keyup.enter="loadConcentration" />
          </div>
          <button type="button" class="btn" :disabled="concLoading" @click="loadConcentration">
            分析
          </button>
        </div>
        <div v-if="concError" class="msg error">{{ concError }}</div>
        <div v-else-if="concentration" class="chart-block">
          <EChart :option="concentrationOption" height="220px" />
          <div class="chart-meta">
            <span class="stat-chip">供应商数：<b>{{ concentration.supplierCount }}</b></span>
            <span class="stat-chip">风险等级：<b>{{ concentration.riskLevel }}</b></span>
          </div>
        </div>
        <div v-else-if="concNoData" class="empty-state">
          <span class="emoji">🔍</span>
          未找到物料「{{ concSearchedTerm }}」的供应数据。
          <br />
          请确认输入的是具体物料名称，例如：冷轧钢板、STM32单片机、光纤跳线；品类名（如“电子元器件”）不会直接作为物料查询。
        </div>
        <div v-else class="empty-state">
          <span class="emoji">📊</span>
          输入具体物料名称后点击「分析」查看集中度风险。
        </div>
      </section>

      <!-- 供应商综合评分 -->
      <section class="panel card">
        <div class="panel-head">
          <div>
            <h1>供应商综合评分</h1>
            <p class="lead">价格 / 质量 / 交期 / 服务 / 风险</p>
          </div>
        </div>
        <div class="search-bar">
          <div class="search-field">
            <label>供应商ID</label>
            <input v-model="scoreSupplierId" placeholder="如：2（上海宝钢）" @keyup.enter="loadScore" />
          </div>
          <button type="button" class="btn" :disabled="scoreLoading" @click="loadScore">
            分析
          </button>
        </div>
        <div v-if="scoreError" class="msg error">{{ scoreError }}</div>
        <div v-else-if="score" class="chart-block">
          <div class="score-total">综合得分 <b>{{ score.totalScore }}</b></div>
          <EChart :option="scoreOption" height="240px" />
        </div>
        <div v-else class="empty-state">
          <span class="emoji">🎯</span>
          输入供应商ID后点击「分析」查看综合评分。
        </div>
      </section>

      <!-- 采购员画像 -->
      <section class="panel card wide">
        <div class="panel-head">
          <div>
            <h1>采购员画像</h1>
            <p class="lead">品类偏好、议价能力与供应商合作网络</p>
          </div>
        </div>
        <div class="search-bar">
          <div class="search-field">
            <label>用户ID</label>
            <input v-model="profileUserId" placeholder="如：1" @keyup.enter="loadProfile" />
          </div>
          <button type="button" class="btn" :disabled="profileLoading" @click="loadProfile">
            分析
          </button>
        </div>
        <div v-if="profileError" class="msg error">{{ profileError }}</div>
        <div v-else-if="profile" class="profile-grid">
          <div class="chart-block">
            <h2>品类覆盖</h2>
            <EChart :option="categoryOption" height="240px" />
          </div>
          <div class="chart-block">
            <h2>议价能力（我的价 vs 市场价）</h2>
            <EChart :option="bargainingOption" height="240px" />
          </div>
          <div class="chart-block">
            <h2>供应商合作网络</h2>
            <div v-if="profile.supplierNetwork && profile.supplierNetwork.length" class="table-wrap">
              <table class="data">
                <thead>
                  <tr>
                    <th>供应商</th>
                    <th>订单数</th>
                    <th>累计金额</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(s, i) in profile.supplierNetwork" :key="i">
                    <td><strong>{{ s.supplierName }}</strong></td>
                    <td class="mono">{{ s.orderCount }}</td>
                    <td class="mono">{{ s.totalAmount }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div v-else class="empty-state">暂无合作记录</div>
          </div>
        </div>
        <div v-else class="empty-state">
          <span class="emoji">🧑‍💼</span>
          输入用户ID后点击「分析」查看采购员画像。
        </div>
      </section>

      <!-- 关联风险穿透 -->
      <section class="panel card wide">
        <div class="panel-head">
          <div>
            <h1>关联风险穿透</h1>
            <p class="lead">股权 / 股东 / 高管多层关联</p>
          </div>
        </div>
        <div class="search-bar">
          <div class="search-field">
            <label>供应商ID</label>
            <input v-model="riskSupplierId" placeholder="如：2（上海宝钢）" @keyup.enter="loadRisk" />
          </div>
          <button type="button" class="btn" :disabled="riskLoading" @click="loadRisk">
            分析
          </button>
        </div>
        <div v-if="riskError" class="msg error">{{ riskError }}</div>
        <div v-else-if="risk.length" class="table-wrap">
          <table class="data">
            <thead>
              <tr>
                <th>关联供应商</th>
                <th>关联深度</th>
                <th>关系链</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(r, i) in risk" :key="i">
                <td><strong>{{ r.relatedName }}</strong></td>
                <td class="mono">{{ r.depth }} 层</td>
                <td>{{ (r.relationChain || []).join(' → ') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty-state">
          <span class="emoji">🕸️</span>
          输入供应商ID后点击「分析」查看关联风险，或该供应商暂无关联企业。
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.analytics > .panel:first-child {
  margin-bottom: 1.25rem;
  background: linear-gradient(135deg, #ffffff 0%, #f1f8f5 100%);
}

.analytics > .panel:first-child .panel-head {
  margin-bottom: 0;
}

.grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1.25rem;
}

.card.wide {
  grid-column: 1 / -1;
}

.chart-block {
  margin-top: 0.35rem;
}

.chart-meta {
  display: flex;
  gap: 0.65rem;
  flex-wrap: wrap;
  justify-content: center;
}

.stat-chip {
  padding: 0.42rem 0.85rem;
  border-radius: 999px;
  font-size: 0.82rem;
  color: var(--muted);
  background: var(--surface-muted);
  border: 1px solid var(--card-border);
}

.stat-chip b {
  color: var(--text);
}

.score-total {
  text-align: center;
  font-size: 0.9rem;
  color: var(--muted);
  margin-bottom: 0.3rem;
}

.score-total b {
  font-size: 1.75rem;
  color: var(--accent-strong);
  letter-spacing: -0.03em;
}

.profile-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1.25rem;
}

.profile-grid .chart-block h2 {
  margin-bottom: 0.5rem;
  font-size: 0.9rem;
  color: var(--muted);
}

@media (max-width: 900px) {
  .grid,
  .profile-grid {
    grid-template-columns: 1fr;
  }
}
</style>