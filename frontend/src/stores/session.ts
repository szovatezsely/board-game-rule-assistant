import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api } from '@/api/client'

/** Whether the app needs the password, and whether this browser has given it. */
export const useSessionStore = defineStore('session', () => {
  const required = ref(false)
  const authenticated = ref(false)
  const loaded = ref(false)

  async function load() {
    try {
      const session = await api.session()
      required.value = session.required
      authenticated.value = session.authenticated
    } catch {
      // The server is unreachable; let the views report that.
      required.value = false
      authenticated.value = true
    }
    loaded.value = true
  }

  async function login(password: string) {
    const session = await api.login(password)
    required.value = session.required
    authenticated.value = session.authenticated
    loaded.value = true
  }

  async function logout() {
    await api.logout()
    authenticated.value = false
  }

  /** Called when an API request reports an expired session. */
  function expire() {
    authenticated.value = false
  }

  return { required, authenticated, loaded, load, login, logout, expire }
})
