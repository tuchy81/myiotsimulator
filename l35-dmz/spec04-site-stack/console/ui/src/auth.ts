import { defineStore } from 'pinia'
import { api } from './api'
import type { Role, User } from './types'

const LEVEL: Record<Role, number> = { viewer: 1, operator: 2, admin: 3 }
export const ROLE_LABEL: Record<Role, string> = { viewer: '조회자', operator: '운영자', admin: '관리자' }

export const useAuth = defineStore('auth', {
  state: () => ({ user: null as User | null, loaded: false, site: '' }),
  actions: {
    async fetchMe() {
      try {
        this.user = await api.get<User>('/auth/me')
      } catch {
        this.user = null
      }
      this.loaded = true
    },
    async login(username: string, password: string) {
      this.user = await api.post<User>('/auth/login', { username, password })
      this.loaded = true
    },
    async logout() {
      try {
        await api.post('/auth/logout')
      } finally {
        this.user = null
      }
    },
    /** 현재 사용자의 역할이 필요한 역할 이상인가 (viewer < operator < admin) */
    can(role: Role): boolean {
      return !!this.user && (LEVEL[this.user.role] ?? 0) >= LEVEL[role]
    },
  },
})
