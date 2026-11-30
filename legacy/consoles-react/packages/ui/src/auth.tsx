import { Button, Center, Paper, PasswordInput, Stack, Text, TextInput, Title } from '@mantine/core';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useState, type FormEvent, type ReactNode } from 'react';
import { api, ApiError } from './api';

/**
 * 인증 계약 (허브·사이트 백엔드 공통):
 *   POST /api/auth/login  {username, password} → {username, roles}
 *   POST /api/auth/logout
 *   GET  /api/auth/me     → {username, roles}  (미인증 401)
 * 역할: VIEWER < OPERATOR < ADMIN
 */
export type Role = 'VIEWER' | 'OPERATOR' | 'ADMIN';
export interface Me {
  username: string;
  roles: Role[];
}

const RANK: Record<Role, number> = { VIEWER: 1, OPERATOR: 2, ADMIN: 3 };
const MeContext = createContext<Me | null>(null);

export function useMe(): Me {
  const me = useContext(MeContext);
  if (!me) throw new Error('useMe outside AuthGate');
  return me;
}

export function hasRole(me: Me, role: Role) {
  return me.roles.some((r) => RANK[r] >= RANK[role]);
}

export function useHasRole(role: Role) {
  return hasRole(useMe(), role);
}

export function AuthGate({ title, children }: { title: string; children: ReactNode }) {
  const q = useQuery({
    queryKey: ['auth', 'me'],
    queryFn: () => api.get<Me>('/api/auth/me'),
    retry: false,
    refetchInterval: 60_000,
  });
  if (q.isLoading) return null;
  if (q.error || !q.data) {
    if (q.error instanceof ApiError && q.error.status !== 401) {
      return (
        <Center h="100vh">
          <Text c="red">백엔드에 연결할 수 없습니다: {q.error.message}</Text>
        </Center>
      );
    }
    return <LoginPage title={title} />;
  }
  return <MeContext.Provider value={q.data}>{children}</MeContext.Provider>;
}

function LoginPage({ title }: { title: string }) {
  const qc = useQueryClient();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await api.post('/api/auth/login', { username, password });
      await qc.invalidateQueries();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Center h="100vh" bg="var(--mantine-color-gray-1)">
      <Paper withBorder p="xl" w={360} radius="md">
        <form onSubmit={submit}>
          <Stack>
            <Title order={3}>{title}</Title>
            <TextInput label="사용자" value={username} onChange={(e) => setUsername(e.currentTarget.value)} autoFocus />
            <PasswordInput label="비밀번호" value={password} onChange={(e) => setPassword(e.currentTarget.value)} />
            {error && (
              <Text c="red" size="sm">
                {error}
              </Text>
            )}
            <Button type="submit" loading={busy}>
              로그인
            </Button>
            <Text size="xs" c="dimmed">
              개발용 계정: admin/admin, operator/operator, viewer/viewer
            </Text>
          </Stack>
        </form>
      </Paper>
    </Center>
  );
}

export async function logout(qcInvalidate: () => Promise<void>) {
  await api.post('/api/auth/logout');
  await qcInvalidate();
}
