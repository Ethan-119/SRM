<script setup>
import { ref, nextTick, onMounted, onBeforeUnmount, computed } from 'vue'
import { sendMessageStream, fetchHistory, clearHistory } from '@/api/agentApi'
import EChart from '@/components/EChart.vue'

const SESSIONS_KEY = 'srm_agent_sessions'
const ACTIVE_KEY = 'srm_agent_active_session'

function loadSessions() {
  try {
    const raw = localStorage.getItem(SESSIONS_KEY)
    return raw ? JSON.parse(raw) : []
  } catch { return [] }
}
function saveSessions(list) {
  localStorage.setItem(SESSIONS_KEY, JSON.stringify(list))
}

function generateSession() {
  return {
    id: 's_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8),
    label: '新对话',
    createdAt: Date.now(),
  }
}

const sessions = ref(loadSessions())
const activeId = ref(localStorage.getItem(ACTIVE_KEY) || '')
const messages = ref([])
const input = ref('')
const sending = ref(false)
const chatBody = ref(null)
let streamController = null
let historyLoadSeq = 0

const activeSession = computed(() => sessions.value.find((s) => s.id === activeId.value))

function scrollBottom() {
  nextTick(() => {
    if (chatBody.value) chatBody.value.scrollTop = chatBody.value.scrollHeight
  })
}

async function loadHistoryFor(sessionId) {
  const seq = ++historyLoadSeq
  messages.value = []
  if (!sessionId) return
  try {
    const list = await fetchHistory(sessionId)
    // 快速切换会话时，忽略已经过期的历史响应，避免把旧会话消息显示到当前会话
    if (seq !== historyLoadSeq || activeId.value !== sessionId) return
    messages.value = (Array.isArray(list) ? list : []).map((m) => {
      if (m.role === 'assistant') {
        const parsed = parseCharts(m.content)
        return { role: m.role, content: parsed.text, charts: parsed.charts }
      }
      return { role: m.role, content: m.content }
    })
    scrollBottom()
  } catch (e) {
    console.warn('加载对话历史失败:', e.message || e)
  }
}

function switchSession(id) {
  if (!id || sending.value) return
  activeId.value = id
  localStorage.setItem(ACTIVE_KEY, id)
  loadHistoryFor(id)
}

function newSession() {
  if (sending.value) return
  const s = generateSession()
  sessions.value.unshift(s)
  saveSessions(sessions.value)
  switchSession(s.id)
}

async function deleteSession(id) {
  if (sending.value || !id) return
  const idx = sessions.value.findIndex((s) => s.id === id)
  if (idx === -1) return
  try {
    await clearHistory(id)
  } catch (e) {
    console.warn('删除对话失败:', e.message || e)
    return
  }

  const currentIdx = sessions.value.findIndex((s) => s.id === id)
  if (currentIdx !== -1) {
    sessions.value.splice(currentIdx, 1)
    saveSessions(sessions.value)
  }
  if (id === activeId.value) {
    if (sessions.value.length > 0) {
      switchSession(sessions.value[0].id)
    } else {
      activeId.value = ''
      localStorage.removeItem(ACTIVE_KEY)
      messages.value = []
    }
  }
}

async function parseStreamError(resp) {
  const text = await resp.text().catch(() => '')
  if (!text) return 'AI 服务暂时不可用，请稍后重试'
  try {
    const body = JSON.parse(text)
    return body.message || body.msg || text.slice(0, 200)
  } catch {
    return text.slice(0, 200)
  }
}

async function send() {
  const text = input.value.trim()
  if (!text || sending.value || !activeId.value) return

  // update session label with first message
  if (activeSession.value && activeSession.value.label === '新对话') {
    activeSession.value.label = text.slice(0, 25) + (text.length > 25 ? '…' : '')
    saveSessions(sessions.value)
  }

  messages.value.push({ role: 'user', content: text })
  messages.value.push({ role: 'assistant', content: '', streaming: true })
  input.value = ''
  sending.value = true
  scrollBottom()

  try {
    streamController = new AbortController()
    const resp = await sendMessageStream(text, activeId.value, streamController.signal)
    if (!resp.ok) {
      throw new Error(await parseStreamError(resp))
    }
    if (!resp.body) {
      throw new Error('AI 服务暂时不可用，请稍后重试')
    }
    const reader = resp.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let doneReceived = false
    const aiMsg = messages.value[messages.value.length - 1]

    while (!doneReceived) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split('\n')
      buffer = lines.pop() || ''
      for (const line of lines) {
        if (!line.startsWith('data: ')) continue
        try {
          const json = JSON.parse(line.slice(6))
          if (json.done) {
            doneReceived = true
            break
          }
          if (json.content) {
            aiMsg.content += json.content
            scrollBottom()
          }
        } catch { /* skip malformed */ }
      }
    }
    aiMsg.streaming = false
    // 流式结束后解析图表块，分离正文与图表
    const parsed = parseCharts(aiMsg.content)
    aiMsg.content = parsed.text
    aiMsg.charts = parsed.charts
    // 如果正文和图表都没有，显示提示
    if (!aiMsg.content && (!aiMsg.charts || aiMsg.charts.length === 0)) {
      aiMsg.content = '抱歉，AI 助手未生成回复，请稍后重试或换个方式提问。'
      aiMsg.error = true
    }
  } catch (err) {
    const aiMsg = messages.value[messages.value.length - 1]
    aiMsg.content = aiMsg.content || err?.message || '抱歉，AI 助手暂时不可用，请稍后重试。'
    aiMsg.streaming = false
    aiMsg.error = true
  } finally {
    sending.value = false
    scrollBottom()
    streamController = null
  }
}

function renderMarkdown(text) {
  if (!text) return ''
  const lines = String(text).replace(/\r\n/g, '\n').split('\n')
  const blocks = []
  let i = 0
  while (i < lines.length) {
    const raw = lines[i]
    const line = raw.trim()

    if (!line) {
      i++
      continue
    }

    // Markdown 表格：当前行是表格行，下一行是分隔行
    if (isTableRow(line) && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const tableLines = []
      while (i < lines.length && isTableRow(lines[i])) {
        tableLines.push(lines[i])
        i++
      }
      blocks.push(renderTable(tableLines))
      continue
    }

    // 标题：# ~ ######
    const heading = line.match(/^(#{1,6})\s*(.+)$/)
    if (heading) {
      const level = heading[1].length
      blocks.push(`<h${level} class="md-heading md-h${level}">${renderInline(heading[2])}</h${level}>`)
      i++
      continue
    }

    // 分隔线
    if (/^(\*\*\*|---|___)$/.test(line)) {
      blocks.push('<hr class="md-hr">')
      i++
      continue
    }

    // 无序列表
    if (/^[-*+]\s+/.test(line)) {
      const items = []
      while (i < lines.length && /^[-*+]\s+/.test(lines[i].trim())) {
        items.push(`<li>${renderInline(lines[i].trim().replace(/^[-*+]\s+/, ''))}</li>`)
        i++
      }
      blocks.push(`<ul class="md-list">${items.join('')}</ul>`)
      continue
    }

    // 有序列表
    if (/^\d+[.)]\s+/.test(line)) {
      const items = []
      while (i < lines.length && /^\d+[.)]\s+/.test(lines[i].trim())) {
        items.push(`<li>${renderInline(lines[i].trim().replace(/^\d+[.)]\s+/, ''))}</li>`)
        i++
      }
      blocks.push(`<ol class="md-list">${items.join('')}</ol>`)
      continue
    }

    // 引用
    if (line.startsWith('>')) {
      const quoteLines = []
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        quoteLines.push(renderInline(lines[i].trim().replace(/^>\s?/, '')))
        i++
      }
      blocks.push(`<blockquote class="md-blockquote">${quoteLines.join('<br>')}</blockquote>`)
      continue
    }

    blocks.push(`<p class="md-p">${renderInline(line)}</p>`)
    i++
  }
  return blocks.join('')
}

function escapeHtml(s) {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

// 行内渲染：转义 + 行内代码 + 粗体/斜体，并清理未配对的 Markdown 标记
function renderInline(s) {
  let r = escapeHtml(String(s ?? ''))
  r = r.replace(/`([^`]+)`/g, '<code>$1</code>')
  r = r.replace(/\*\*\*(.+?)\*\*\*/g, '<strong><em>$1</em></strong>')
  r = r.replace(/___(.+?)___/g, '<strong><em>$1</em></strong>')
  r = r.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
  r = r.replace(/__(.+?)__/g, '<strong>$1</strong>')
  r = r.replace(/\*([^*\n]+?)\*/g, '<em>$1</em>')
  r = r.replace(/\*{2,}/g, '')
  return r
}

function isTableRow(line) {
  return line.trim().startsWith('|')
}

function isTableSeparator(line) {
  if (!line.includes('-')) return false
  const cells = line.split('|').map((c) => c.trim()).filter((c) => c !== '')
  return cells.length > 0 && cells.every((c) => /^:?-{3,}:?$/.test(c))
}

function renderTable(lines) {
  const header = splitRow(lines[0])
  const dataRows = lines.slice(2).map(splitRow)
  const thead = header.map((h) => `<th>${renderInline(h)}</th>`).join('')
  const tbody = dataRows
    .map((row) => {
      const tds = header.map((_, idx) => `<td>${renderInline(row[idx] ?? '')}</td>`).join('')
      return `<tr>${tds}</tr>`
    })
    .join('')
  return `<div class="md-table-wrap"><table class="md-table"><thead><tr>${thead}</tr></thead><tbody>${tbody}</tbody></table></div>`
}

function splitRow(line) {
  let s = line.trim()
  if (s.startsWith('|')) s = s.slice(1)
  if (s.endsWith('|')) s = s.slice(0, -1)
  return s.split('|').map((c) => c.trim())
}

// 从回复中解析 ```chart 围栏块，返回 { text, charts }
function parseCharts(content) {
  const charts = []
  let text = content || ''
  text = text.replace(/```chart\s*([\s\S]*?)```/g, (_, json) => {
    try {
      const spec = JSON.parse(json.trim())
      if (spec && typeof spec === 'object') charts.push(spec)
    } catch { /* 忽略非法 JSON */ }
    return ''
  })
  return { text: text.trim(), charts }
}

// 流式渲染时隐藏图表块（含未闭合的围栏）
function stripChartBlocks(text) {
  if (!text) return ''
  return text
    .replace(/```chart\s*[\s\S]*?```/g, '')
    .replace(/```chart[\s\S]*$/g, '')
}

// 将语义化的图表 spec 转换为 ECharts option
function buildChartOption(spec) {
  if (!spec || !spec.type) return {}
  switch (spec.type) {
    case 'gauge': {
      const max = Number(spec.max) || 1
      return {
        backgroundColor: 'transparent',
        series: [
          {
            type: 'gauge',
            min: Number(spec.min) || 0,
            max,
            startAngle: 210,
            endAngle: -30,
            radius: '95%',
            axisLine: { lineStyle: { width: 14, color: [[1, '#0f766e']] } },
            pointer: { show: false },
            axisTick: { show: false },
            splitLine: { show: false },
            axisLabel: { show: false },
            detail: {
              valueAnimation: true,
              fontSize: 28,
              color: '#1d2b26',
              formatter: (x) => (max <= 1 ? (x * 100).toFixed(1) + '%' : x.toFixed(0)),
              offsetCenter: [0, '0%'],
            },
            data: [{ value: Number(spec.value) || 0, name: spec.name || '' }],
          },
        ],
      }
    }
    case 'radar': {
      const indicators = (spec.indicators || []).map((n) => ({ name: n, max: 100 }))
      const palette = [
        { line: '#0f766e', area: 'rgba(15,118,110,0.18)' },
        { line: '#d97706', area: 'rgba(217,119,6,0.18)' },
        { line: '#2563eb', area: 'rgba(37,99,235,0.16)' },
        { line: '#c24155', area: 'rgba(194,65,85,0.16)' },
        { line: '#7c6f9a', area: 'rgba(124,111,154,0.16)' },
        { line: '#23845f', area: 'rgba(35,132,95,0.16)' },
      ]
      const seriesData = (spec.series || []).map((s, i) => {
        const color = palette[i % palette.length]
        return {
          value: s.values || [],
          name: s.name || `供应商${i + 1}`,
          symbol: 'circle',
          symbolSize: 4,
          areaStyle: { color: color.area },
          lineStyle: { color: color.line, width: 2 },
          itemStyle: { color: color.line },
        }
      })
      const showLegend = seriesData.length > 1
      return {
        backgroundColor: 'transparent',
        tooltip: {
          trigger: 'item',
          backgroundColor: '#ffffff',
          borderColor: 'rgba(27,48,41,0.12)',
          textStyle: { color: '#1d2b26' },
        },
        legend: showLegend
          ? {
              bottom: 0,
              type: 'scroll',
              data: seriesData.map((s) => s.name),
              textStyle: { color: '#62716b' },
              itemWidth: 14,
              itemHeight: 8,
            }
          : { show: false },
        radar: {
          indicator: indicators,
          radius: showLegend ? '56%' : '62%',
          center: ['50%', showLegend ? '43%' : '50%'],
          splitNumber: 4,
          axisName: { color: '#62716b' },
          splitLine: { lineStyle: { color: 'rgba(27,48,41,0.12)' } },
          splitArea: { areaStyle: { color: ['rgba(15,118,110,0.03)', 'rgba(15,118,110,0.07)'] } },
          axisLine: { lineStyle: { color: 'rgba(27,48,41,0.12)' } },
        },
        series: [
          {
            type: 'radar',
            data: seriesData,
            emphasis: { lineStyle: { width: 3 }, areaStyle: { opacity: 0.25 } },
          },
        ],
      }
    }
    case 'bar': {
      const palette = ['#0f766e', '#d97706', '#2f9e75', '#7c6f9a', '#c24155']
      const cats = spec.categories || []
      // 分类多或名称长时旋转 X 轴标签，避免文字重叠
      const maxLen = cats.reduce((m, c) => Math.max(m, String(c ?? '').length), 0)
      const crowded = cats.length > 3 || maxLen > 6
      const rotate = crowded ? 30 : 0
      return {
        backgroundColor: 'transparent',
        tooltip: { trigger: 'axis', backgroundColor: '#ffffff', borderColor: 'rgba(27,48,41,0.12)', textStyle: { color: '#1d2b26' } },
        legend: { top: 0, textStyle: { color: '#62716b' } },
        grid: { left: 50, right: 20, top: 36, bottom: crowded ? 68 : 40 },
        xAxis: {
          type: 'category',
          data: cats,
          axisLabel: { color: '#62716b', interval: 0, rotate },
        },
        yAxis: {
          type: 'value',
          axisLabel: { color: '#62716b' },
          splitLine: { lineStyle: { color: 'rgba(27,48,41,0.10)' } },
        },
        series: (spec.series || []).map((s, i) => ({
          name: s.name,
          type: 'bar',
          data: s.values || [],
          itemStyle: { color: palette[i % palette.length], borderRadius: [4, 4, 0, 0] },
        })),
      }
    }
    case 'pie': {
      return {
        backgroundColor: 'transparent',
        tooltip: { trigger: 'item', backgroundColor: '#ffffff', borderColor: 'rgba(27,48,41,0.12)', textStyle: { color: '#1d2b26' } },
        // 名称统一走底部图例（可滚动），扇区外不再放标签，避免分类多时标签互相重叠
        legend: { bottom: 0, type: 'scroll', textStyle: { color: '#62716b' } },
        series: [
          {
            type: 'pie',
            radius: ['42%', '68%'],
            center: ['50%', '40%'],
            data: (spec.data || []).map((d) => ({ name: d.name, value: d.value })),
            label: { show: false },
            emphasis: { label: { show: true, color: '#1d2b26', formatter: '{b}: {c}' } },
            itemStyle: { borderColor: '#ffffff', borderWidth: 2 },
          },
        ],
      }
    }
    default:
      return {}
  }
}

function onKeydown(e) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    send()
  }
}

onMounted(() => {
  if (activeId.value && activeSession.value) {
    loadHistoryFor(activeId.value)
  } else if (sessions.value.length > 0) {
    switchSession(sessions.value[0].id)
  } else {
    activeId.value = ''
    localStorage.removeItem(ACTIVE_KEY)
    messages.value = []
  }
})

// 切页/卸载时主动断开正在进行的流式请求，避免孤儿连接
onBeforeUnmount(() => {
  if (streamController) {
    streamController.abort()
    streamController = null
  }
})
</script>

<template>
  <div class="page agent-page">
    <div class="agent-layout">
      <!-- 侧边栏：会话列表 -->
      <aside class="agent-sidebar">
        <div class="sidebar-head">
          <h2>对话记录</h2>
          <button type="button" class="btn" :disabled="sending" @click="newSession">新建对话</button>
        </div>
        <div class="session-list">
          <div v-if="sessions.length === 0" class="session-empty">
            暂无对话，点击上方按钮开始
          </div>
          <div
            v-for="s in sessions"
            :key="s.id"
            class="session-item"
            :class="{ active: s.id === activeId }"
            @click="switchSession(s.id)"
          >
            <span class="session-label">{{ s.label }}</span>
            <button
              type="button"
              class="session-delete"
              title="删除对话"
              @click.stop="deleteSession(s.id)"
            >&times;</button>
          </div>
        </div>
      </aside>

      <!-- 主聊天区 -->
      <section class="panel agent-panel">
        <div class="panel-head">
          <div>
            <h1>智能采购助手</h1>
            <p class="lead">询价、比价、供应商推荐、订单咨询</p>
          </div>
        </div>

        <div ref="chatBody" class="chat-body">
          <div v-if="!activeId" class="chat-placeholder">
            <span class="placeholder-icon">&#x1F916;</span>
            <p>点击左侧「新建对话」开始使用智能助手</p>
          </div>
          <div v-else-if="messages.length === 0" class="chat-placeholder">
            <span class="placeholder-icon">&#x1F916;</span>
            <p>我是您的智能采购助手，可以帮您：</p>
            <ul>
              <li>搜索供应商（按地区、品类、资质）</li>
              <li>查询物料历史价格</li>
              <li>计算采购成本与阶梯折扣</li>
              <li>了解供应商/订单状态流转规则</li>
              <li>智能分析（集中度风险、供应商评分、采购画像）</li>
            </ul>
          </div>

          <div
            v-for="(msg, i) in messages"
            :key="i"
            class="chat-msg"
            :class="{ user: msg.role === 'user', error: msg.error }"
          >
            <div class="chat-msg-bubble">
              <span class="chat-msg-role">{{ msg.role === 'user' ? '你' : 'AI' }}</span>
              <div v-if="msg.role === 'assistant'">
                <div v-html="renderMarkdown(msg.streaming ? stripChartBlocks(msg.content) : msg.content) || (msg.streaming ? '思考中…' : '')" />
                <div v-if="!msg.streaming && msg.charts && msg.charts.length" class="chat-charts">
                  <div v-for="(c, ci) in msg.charts" :key="ci" class="chat-chart">
                    <div class="chat-chart-title">{{ c.title }}</div>
                    <EChart :option="buildChartOption(c)" height="240px" />
                  </div>
                </div>
              </div>
              <div v-else>{{ msg.content }}</div>
            </div>
          </div>
        </div>

        <div class="chat-input-bar">
          <textarea
            v-model="input"
            placeholder="输入问题，例如：帮我找华东地区电子元器件的供应商"
            :disabled="sending || !activeId"
            rows="2"
            @keydown="onKeydown"
          />
          <button type="button" class="btn" :disabled="sending || !input.trim() || !activeId" @click="send">
            {{ sending ? '发送' : '发送' }}
          </button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.agent-page {
  max-width: 1240px;
}

.agent-layout {
  display: flex;
  gap: 1.1rem;
  height: calc(100vh - 138px);
  min-height: 560px;
}

/* ---- 侧边栏 ---- */
.agent-sidebar {
  width: 256px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  border-radius: var(--radius);
  border: 1px solid var(--card-border);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
  overflow: hidden;
}

.sidebar-head {
  padding: 1rem 1rem 0.9rem;
  border-bottom: 1px solid var(--card-border);
  display: flex;
  flex-direction: column;
  gap: 0.65rem;
}

.sidebar-head h2 {
  margin: 0;
  font-size: 0.76rem;
  color: var(--muted);
  text-transform: uppercase;
  letter-spacing: 0.06em;
}

.sidebar-head .btn {
  width: 100%;
  padding: 0.48rem 0.75rem;
  font-size: 0.82rem;
}

.session-list {
  flex: 1;
  overflow-y: auto;
  padding: 0.45rem 0;
}

.session-empty {
  padding: 1.1rem 1rem;
  font-size: 0.8rem;
  color: var(--muted);
  text-align: center;
  line-height: 1.7;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 0.35rem;
  padding: 0.64rem 1rem;
  cursor: pointer;
  font-size: 0.82rem;
  color: var(--muted);
  border-left: 3px solid transparent;
  transition: background 0.14s ease, color 0.14s ease;
}

.session-item:hover {
  background: var(--surface-muted);
  color: var(--text);
}

.session-item.active {
  color: var(--accent-strong);
  border-left-color: var(--accent);
  background: var(--accent-soft);
  font-weight: 600;
}

.session-label {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-delete {
  background: none;
  border: none;
  color: var(--dim);
  cursor: pointer;
  font-size: 1.1rem;
  padding: 0 0.2rem;
  opacity: 0;
  transition: opacity 0.12s ease, color 0.12s ease;
  line-height: 1;
}

.session-item:hover .session-delete {
  opacity: 1;
}

.session-delete:hover {
  color: var(--danger);
}

/* ---- 聊天面板 ---- */
.agent-panel {
  flex: 1;
  display: flex;
  flex-direction: column;
  margin-bottom: 0;
  padding: 0;
  overflow: hidden;
}

.agent-panel .panel-head {
  padding: 1rem 1.25rem;
  margin-bottom: 0;
  border-bottom: 1px solid var(--card-border);
}

.chat-body {
  flex: 1;
  overflow-y: auto;
  padding: 1.15rem 1.25rem;
  background: #fcfdfc;
}

.chat-placeholder {
  text-align: center;
  padding: 2.6rem 1rem;
  color: var(--muted);
}

.chat-placeholder .placeholder-icon {
  font-size: 2.5rem;
  display: block;
  margin-bottom: 0.55rem;
}

.chat-placeholder ul {
  display: inline-block;
  text-align: left;
  margin-top: 0.75rem;
  line-height: 1.95;
  font-size: 0.88rem;
}

.chat-msg {
  display: flex;
  margin-bottom: 1.05rem;
}

.chat-msg.user {
  justify-content: flex-end;
}

.chat-msg-bubble {
  max-width: 76%;
  padding: 0.72rem 0.95rem;
  border-radius: 14px;
  font-size: 0.9rem;
  line-height: 1.65;
}

.chat-msg-role {
  display: block;
  font-size: 0.7rem;
  font-weight: 700;
  margin-bottom: 0.24rem;
  color: var(--dim);
  text-transform: uppercase;
  letter-spacing: 0.05em;
}

.chat-msg.user .chat-msg-bubble {
  background: #e8f4f1;
  border: 1px solid rgba(15, 118, 110, 0.16);
  border-bottom-right-radius: 4px;
}

.chat-msg:not(.user) .chat-msg-bubble {
  background: var(--surface);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-sm);
  border-bottom-left-radius: 4px;
}
/* Markdown rendered inside v-html */
.chat-msg-bubble :deep(.md-p) {
  margin: 0.22rem 0;
  line-height: 1.72;
}

.chat-msg-bubble :deep(.md-heading) {
  margin: 0.72rem 0 0.32rem;
  color: var(--text);
  font-weight: 700;
  line-height: 1.38;
}

.chat-msg-bubble :deep(.md-h1) {
  font-size: 1.12rem;
}

.chat-msg-bubble :deep(.md-h2) {
  font-size: 1.02rem;
}

.chat-msg-bubble :deep(.md-h3),
.chat-msg-bubble :deep(.md-h4),
.chat-msg-bubble :deep(.md-h5),
.chat-msg-bubble :deep(.md-h6) {
  font-size: 0.94rem;
}

.chat-msg-bubble :deep(.md-list) {
  margin: 0.25rem 0 0.55rem 1.15rem;
  padding: 0;
  line-height: 1.72;
}

.chat-msg-bubble :deep(.md-list li) {
  margin: 0.16rem 0;
}

.chat-msg-bubble :deep(.md-blockquote) {
  margin: 0.45rem 0;
  padding: 0.38rem 0.7rem;
  border-left: 3px solid var(--accent);
  border-radius: 0 8px 8px 0;
  background: var(--accent-soft);
  color: var(--muted);
}

.chat-msg-bubble :deep(.md-hr) {
  margin: 0.72rem 0;
  border: 0;
  border-top: 1px solid var(--card-border);
}

.chat-msg.error .chat-msg-bubble {
  background: var(--danger-bg);
  border-color: #f3ccd3;
  color: #9f2f40;
}

.chat-charts {
  margin-top: 0.8rem;
  display: flex;
  flex-direction: column;
  gap: 0.85rem;
}

.chat-chart {
  padding: 0.7rem 0.75rem;
  border-radius: 12px;
  background: var(--surface-muted);
  border: 1px solid var(--card-border);
}

.chat-chart-title {
  font-size: 0.8rem;
  font-weight: 700;
  color: var(--muted);
  margin-bottom: 0.25rem;
}

.chat-input-bar {
  display: flex;
  gap: 0.6rem;
  padding: 0.85rem 1rem;
  border-top: 1px solid var(--card-border);
  background: #f9fbfa;
}

.chat-input-bar textarea {
  flex: 1;
  border: 1px solid var(--card-border-strong);
  border-radius: 11px;
  padding: 0.58rem 0.75rem;
  font-size: 0.875rem;
  resize: none;
  font-family: inherit;
  color: var(--text);
  background: var(--surface);
  outline: none;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.chat-input-bar textarea:focus {
  border-color: rgba(15, 118, 110, 0.55);
  box-shadow: 0 0 0 3px rgba(15, 118, 110, 0.11);
}

.chat-input-bar .btn {
  align-self: flex-end;
  white-space: nowrap;
}

@media (max-width: 700px) {
  .agent-layout {
    flex-direction: column;
    height: auto;
  }

  .agent-sidebar {
    width: 100%;
    max-height: 220px;
  }

  .agent-panel {
    min-height: 480px;
  }

  .chat-msg-bubble {
    max-width: 88%;
  }
}
</style>