import { createApp } from 'vue'
import { createPinia } from 'pinia'

// Fonts are bundled rather than fetched from a CDN, so the app renders in its
// intended typography with no outbound requests at runtime.
//
// Only the latin and latin-ext subsets are imported: latin-ext is what carries
// the Hungarian ő and ű, and pulling the Cyrillic/Greek subsets as well would
// roughly triple the font payload for glyphs this UI never renders.
import '@fontsource/inter/latin-400.css'
import '@fontsource/inter/latin-ext-400.css'
import '@fontsource/inter/latin-500.css'
import '@fontsource/inter/latin-ext-500.css'
import '@fontsource/inter/latin-600.css'
import '@fontsource/inter/latin-ext-600.css'
// Roboto Slab only in the light cuts the dark design uses: 300 for display
// headings, 400 for the wordmark and section titles.
import '@fontsource/roboto-slab/latin-300.css'
import '@fontsource/roboto-slab/latin-ext-300.css'
import '@fontsource/roboto-slab/latin-400.css'
import '@fontsource/roboto-slab/latin-ext-400.css'
import './assets/styles/main.css'

import App from './App.vue'
import { setUnauthorizedHandler } from './api/client'
import { router } from './router'
import { useSessionStore } from './stores/session'

const app = createApp(App).use(createPinia()).use(router)

// A session that expires mid-use sends the user back to the login page, and
// back to where they were after logging in again.
setUnauthorizedHandler(() => {
  useSessionStore().expire()
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    void router.push({ name: 'login', query: current.fullPath !== '/' ? { vissza: current.fullPath } : {} })
  }
})

app.mount('#app')
