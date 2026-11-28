import { AppShell, Badge, Burger, Group, Menu, NavLink, Text, UnstyledButton } from '@mantine/core';
import { useDisclosure } from '@mantine/hooks';
import { useQueryClient } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { NavLink as RouterLink, useLocation } from 'react-router-dom';
import { logout, useMe } from './auth';

export interface NavItem {
  to: string;
  label: string;
  code?: string; // 화면 번호 (H1, S2 …)
}

export function AppLayout({
  title,
  zone,
  nav,
  headerRight,
  children,
}: {
  title: string;
  zone: string;
  nav: NavItem[];
  headerRight?: ReactNode;
  children: ReactNode;
}) {
  const [opened, { toggle }] = useDisclosure();
  const me = useMe();
  const qc = useQueryClient();
  const loc = useLocation();

  return (
    <AppShell header={{ height: 52 }} navbar={{ width: 220, breakpoint: 'sm', collapsed: { mobile: !opened } }} padding="md">
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between" wrap="nowrap">
          <Group gap="sm" wrap="nowrap">
            <Burger opened={opened} onClick={toggle} hiddenFrom="sm" size="sm" />
            <Text fw={600}>{title}</Text>
            <Badge variant="light" color="gray">
              {zone}
            </Badge>
          </Group>
          <Group gap="sm" wrap="nowrap">
            {headerRight}
            <Menu position="bottom-end">
              <Menu.Target>
                <UnstyledButton>
                  <Text size="sm">
                    {me.username} <Text span c="dimmed" size="xs">({me.roles.join(', ')})</Text>
                  </Text>
                </UnstyledButton>
              </Menu.Target>
              <Menu.Dropdown>
                <Menu.Item onClick={() => logout(() => qc.invalidateQueries())}>로그아웃</Menu.Item>
              </Menu.Dropdown>
            </Menu>
          </Group>
        </Group>
      </AppShell.Header>
      <AppShell.Navbar p="xs">
        {nav.map((n) => (
          <NavLink
            key={n.to}
            component={RouterLink}
            to={n.to}
            label={n.label}
            leftSection={n.code ? <Text size="xs" c="dimmed" w={22}>{n.code}</Text> : undefined}
            active={n.to === '/' ? loc.pathname === '/' : loc.pathname.startsWith(n.to)}
            onClick={() => opened && toggle()}
          />
        ))}
      </AppShell.Navbar>
      <AppShell.Main bg="var(--mantine-color-gray-0)">{children}</AppShell.Main>
    </AppShell>
  );
}
