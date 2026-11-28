import { Select } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api } from '@myiot/ui';
import { createContext, useContext, useState, type ReactNode } from 'react';
import type { Site } from './types';

/** 상단 사이트 선택 (전체/개별) — 모든 화면 필터에 적용 (01 §3.2). */
interface SiteCtx {
  site: string | null;
  setSite: (s: string | null) => void;
  sites: Site[];
}

const Ctx = createContext<SiteCtx>({ site: null, setSite: () => {}, sites: [] });

export function SiteProvider({ children }: { children: ReactNode }) {
  const [site, setSiteState] = useState<string | null>(() => {
    try {
      return localStorage.getItem('hub.site');
    } catch {
      return null;
    }
  });
  const q = useQuery({ queryKey: ['sites'], queryFn: () => api.get<Site[]>('/api/registry/sites'), refetchInterval: 30_000 });
  const setSite = (s: string | null) => {
    setSiteState(s);
    try {
      if (s) localStorage.setItem('hub.site', s);
      else localStorage.removeItem('hub.site');
    } catch {
      // 저장 실패는 무시
    }
  };
  return <Ctx.Provider value={{ site, setSite, sites: q.data ?? [] }}>{children}</Ctx.Provider>;
}

export const useSite = () => useContext(Ctx);

export function SiteSelect() {
  const { site, setSite, sites } = useSite();
  return (
    <Select
      size="xs"
      w={180}
      placeholder="전체 사이트"
      clearable
      value={site}
      onChange={setSite}
      data={sites.map((s) => ({ value: s.site_code, label: s.site_code }))}
    />
  );
}

/** 사이트 쿼리스트링 파라미터 */
export function siteQs(site: string | null) {
  return site ? `site=${encodeURIComponent(site)}` : '';
}
