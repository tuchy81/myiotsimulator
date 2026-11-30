import { defineStore } from 'pinia'
import { api } from '../api'

const RANK = ['viewer', 'operator', 'admin']

export const useAuth = defineStore('auth', {
  state: () => ({ username: '' as string, role: '' as string, loaded: false }),
  getters: {
    loggedIn: (s) => !!s.username,
    roleLabel: (s) => ({ viewer: '조회', operator: '운영', admin: '관리' } as Record<string, string>)[s.role] || s.role,
  },
  actions: {
    can(role: string) {
      return RANK.indexOf(this.role) >= RANK.indexOf(role)
    },
    async load() {
      try {
        const me = await api.get('/auth/me')
        this.username = me.username
        this.role = me.role
      } catch {
        this.username = ''
        this.role = ''
      }
      this.loaded = true
    },
    async login(username: string, password: string) {
      const me = await api.post('/auth/login', { username, password })
      this.username = me.username
      this.role = me.role
      this.loaded = true
    },
    async logout() {
      try {
        await api.post('/auth/logout')
      } finally {
        this.username = ''
        this.role = ''
      }
    },
  },
})
