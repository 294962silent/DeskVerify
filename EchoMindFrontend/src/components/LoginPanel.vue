<template>
  <main class="auth-shell">
    <section class="auth-card" aria-labelledby="auth-title">
      <div class="auth-brand">
        <span class="brand-mark">E</span>
        <span class="brand-name">DeskVerify</span>
      </div>
      <span class="kicker">Agent workspace</span>
      <h1 id="auth-title">登录客服工作台</h1>
      <p class="auth-lede">使用租户账号登录，或粘贴现有外部 JWT。</p>

      <form class="auth-form" @submit.prevent="submit">
        <label>
          <span>邮箱</span>
          <input
            v-model="email"
            type="email"
            autocomplete="username"
            placeholder="you@company.com"
            required
          />
        </label>
        <label>
          <span>密码</span>
          <input
            v-model="password"
            type="password"
            autocomplete="current-password"
            minlength="8"
            placeholder="至少 8 位"
            required
          />
        </label>
        <label>
          <span>租户 ID <small>多租户时填写</small></span>
          <input v-model="tenantId" autocomplete="organization" placeholder="acme" />
        </label>

        <p v-if="message" class="auth-error" role="alert">{{ message }}</p>

        <button type="submit" :disabled="busy || loading">
          {{ busy ? '登录中...' : (loading ? '恢复会话...' : '登录') }}
        </button>
      </form>

      <button type="button" class="auth-link" @click="externalOpen = !externalOpen">
        {{ externalOpen ? '收起外部 JWT' : '使用外部 JWT' }}
      </button>
      <div v-if="externalOpen" class="auth-external">
        <label>
          <span>访问令牌</span>
          <input
            v-model="externalToken"
            type="password"
            autocomplete="off"
            placeholder="粘贴企业 IdP 或演示脚本签发的 JWT"
          />
        </label>
        <button type="button" class="quiet-button" :disabled="!externalToken.trim()" @click="useExternal">
          使用此令牌
        </button>
      </div>

      <p class="auth-hint">演示账号：customer@acme.test / Demo123!</p>
    </section>
  </main>
</template>

<script setup>
import { computed, ref } from 'vue'
import { login } from '../lib/auth.js'

const props = defineProps({
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' }
})
const emit = defineEmits(['authenticated', 'external-token'])

const email = ref('')
const password = ref('')
const tenantId = ref('')
const externalToken = ref('')
const externalOpen = ref(false)
const busy = ref(false)
const localError = ref('')

const message = computed(() => localError.value || props.error)

async function submit() {
  if (busy.value || props.loading) return
  busy.value = true
  localError.value = ''
  try {
    const session = await login(email.value, password.value, tenantId.value)
    emit('authenticated', session)
  } catch (error) {
    localError.value = loginErrorMessage(error)
  } finally {
    busy.value = false
  }
}

function useExternal() {
  localError.value = ''
  emit('external-token', externalToken.value.trim())
}

function loginErrorMessage(error) {
  if (error?.code === 'TENANT_SELECTION_REQUIRED') {
    return '该账号属于多个租户，请填写租户 ID 后重试。'
  }
  if (error?.code === 'INVALID_CREDENTIALS') {
    return '邮箱或密码错误。'
  }
  if (error?.code === 'RATE_LIMITED') {
    return '登录尝试过于频繁，请稍后再试。'
  }
  if (error?.code === 'VALIDATION_FAILED') {
    return '请输入有效的邮箱和至少 8 位密码。'
  }
  return error?.message || '登录失败，请检查后端连接。'
}
</script>
