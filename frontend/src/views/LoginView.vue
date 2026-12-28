<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const route = useRoute()
const router = useRouter()

const password = ref('')
const submitting = ref(false)
const errorMessage = ref<string | null>(null)

async function submit() {
  if (!password.value || submitting.value) return
  submitting.value = true
  errorMessage.value = null
  try {
    await session.login(password.value)
    const target = typeof route.query.vissza === 'string' ? route.query.vissza : '/'
    // Only paths inside the app, never an address somewhere else.
    await router.replace(target.startsWith('/') && !target.startsWith('//') ? target : '/')
  } catch (e) {
    errorMessage.value = e instanceof ApiError ? e.message : 'A belépés nem sikerült.'
    password.value = ''
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="container login">
    <form class="panel login__panel" @submit.prevent="submit">
      <span class="eyebrow eyebrow--accent">Belépés</span>
      <h1 class="display--sm login__title">Add meg a jelszót</h1>
      <p class="muted login__lead">
        A szabálykönyvtár jelszóval védett. A belépés ezen az eszközön 30 napig érvényes.
      </p>

      <label class="field">
        <span class="field__label">Jelszó</span>
        <input
          v-model="password"
          class="input"
          type="password"
          autocomplete="current-password"
          autofocus
          required
        />
      </label>

      <p v-if="errorMessage" class="alert alert--error login__error">{{ errorMessage }}</p>

      <button type="submit" class="btn btn--primary login__submit" :disabled="!password || submitting">
        <span v-if="submitting" class="spinner" aria-hidden="true"></span>
        {{ submitting ? 'Belépés…' : 'Belépés' }}
      </button>
    </form>
  </section>
</template>

<style scoped>
.login {
  display: flex;
  justify-content: center;
  padding-top: 64px;
  padding-bottom: 64px;
}

/* Same inner spacing as the upload panel, so nothing touches the border. */
.login__panel {
  width: 100%;
  max-width: 440px;
  padding: 32px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* The panel's gap already spaces the field. */
.login__panel .field {
  margin-bottom: 0;
}

.login__title {
  margin: 0;
}

.login__lead {
  margin: 0;
}

.login__error {
  margin: 0;
}

.login__submit {
  align-self: flex-start;
  margin-top: 4px;
}

@media (max-width: 700px) {
  .login__panel {
    padding: 22px 18px;
  }
}
</style>
