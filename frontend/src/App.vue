<script setup>
import { computed, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { clearAuth, getUsername, getIsAdmin } from '@/auth/session'
import { logout as logoutApi } from '@/api/authApi'

const route = useRoute()
const router = useRouter()

const showShell = computed(() => route.meta.requiresAuth === true)

const displayName = ref('')
const isAdmin = ref(false)
const userInitial = computed(() => {
  const name = (displayName.value || 'U').trim()
  return name.slice(0, 1).toUpperCase()
})

watch(
  () => route.fullPath,
  () => {
    displayName.value = getUsername() || ''
    isAdmin.value = getIsAdmin()
  },
  { immediate: true }
)

async function logout() {
  try { await logoutApi() } catch (_) { /* 即使服务端调用失败也清除本地 */ }
  clearAuth()
  router.push('/login')
}
</script>

<template>
  <div class="app-root">
    <header v-if="showShell" class="app-nav">
      <div class="app-nav-inner">
        <RouterLink to="/supplier" class="app-nav-brand" aria-label="返回供应商列表">
          <span class="app-nav-mark">SRM</span>
          <span class="app-nav-brand-text">
            <strong>SRM 管理端</strong>
            <small>供应商关系管理</small>
          </span>
        </RouterLink>
        <nav class="app-nav-links" aria-label="主导航">
          <RouterLink to="/supplier">供应商</RouterLink>
          <RouterLink to="/orders">采购订单</RouterLink>
          <RouterLink to="/agent">智能助手</RouterLink>
          <RouterLink to="/analytics">智能分析</RouterLink>
          <RouterLink v-if="isAdmin" to="/knowledge">知识库</RouterLink>
        </nav>
        <div class="app-nav-user">
          <span class="nav-user-avatar" aria-hidden="true">{{ userInitial }}</span>
          <span v-if="displayName" class="nav-user-name">{{ displayName }}</span>
          <button type="button" class="btn secondary btn-nav" @click="logout">
            退出登录
          </button>
        </div>
      </div>
    </header>
    <RouterView />
  </div>
</template>
