import { createRouter, createWebHistory } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import GameView from '@/views/GameView.vue'
import LibraryView from '@/views/LibraryView.vue'
import LoginView from '@/views/LoginView.vue'
import NotFoundView from '@/views/NotFoundView.vue'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'library', component: LibraryView },
    { path: '/belepes', name: 'login', component: LoginView },
    { path: '/jatek/:id', name: 'game', component: GameView, props: true },
    { path: '/:pathMatch(.*)*', name: 'not-found', component: NotFoundView },
  ],
  scrollBehavior: () => ({ top: 0 }),
})

/** Everything but the login page needs the password, when the server asks for one. */
router.beforeEach(async (to) => {
  const session = useSessionStore()
  if (!session.loaded) await session.load()
  const locked = session.required && !session.authenticated
  if (locked && to.name !== 'login') {
    return { name: 'login', query: to.fullPath !== '/' ? { vissza: to.fullPath } : {} }
  }
  if (!locked && to.name === 'login') return { name: 'library' }
  return true
})
