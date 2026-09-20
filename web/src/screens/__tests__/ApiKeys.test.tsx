import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ApiKeyCreated, ApiKeyRecord } from '../../api/types';
import { ApiKeys } from '../ApiKeys';

const apiRequestMock = vi.fn();
vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    apiRequest: (...args: unknown[]) => apiRequestMock(...args),
  };
});

function renderKeys() {
  return render(
    <MemoryRouter initialEntries={['/settings/api-keys']}>
      <ApiKeys />
    </MemoryRouter>,
  );
}

const EXISTING: ApiKeyRecord[] = [
  {
    id: 'k-1',
    label: 'Store backend',
    scopes: ['checkouts:write'],
    created_at: '2026-09-01T10:00:00Z',
    last_used_at: '2026-09-10T10:00:00Z',
    status: 'active',
  },
];

beforeEach(() => {
  apiRequestMock.mockReset();
  apiRequestMock.mockImplementation((path: string, opts?: { body?: { pin?: string } }) => {
    if (path === '/api-keys') return Promise.resolve(EXISTING);
    if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: `pt-${opts?.body?.pin ?? ''}` });
    if (path === '/api-keys' && opts) return Promise.resolve({});
    return Promise.resolve({});
  });
});

describe('ApiKeys — list', () => {
  it('lists keys without any secret material', async () => {
    renderKeys();
    expect(await screen.findByText('Store backend')).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/sk-/);
  });
});

describe('ApiKeys — create', () => {
  it('creates with PIN and shows the secret exactly once', async () => {
    const user = userEvent.setup();
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string; body?: { pin?: string } }) => {
      if (path === '/api-keys' && opts?.method === 'POST') {
        return Promise.resolve({
          id: 'k-2',
          label: 'New key',
          scopes: ['checkouts:write'],
          created_at: '2026-09-18T10:00:00Z',
          status: 'active',
          secret: 'sk-test-9f8e7d6c',
        } satisfies ApiKeyCreated);
      }
      if (path === '/api-keys') return Promise.resolve(EXISTING);
      if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt' });
      return Promise.resolve({});
    });
    renderKeys();

    await user.click(await screen.findByRole('button', { name: /create api key/i }));
    await user.type(screen.getByLabelText(/^label$/i), 'New key');
    // Confirm inside the sheet.
    const confirm = await screen.findByRole('button', { name: /create with pin/i });
    await user.type(screen.getByLabelText(/pin$/i), '1234');
    await user.click(confirm);

    await waitFor(() => {
      expect(screen.getByText(/copy your secret now/i)).toBeInTheDocument();
    });
    expect(screen.getByText('sk-test-9f8e7d6c')).toBeInTheDocument();

    // Dismissing the reveal removes the secret from the DOM permanently.
    await user.click(screen.getByRole('button', { name: /i've stored it safely/i }));
    expect(screen.queryByText('sk-test-9f8e7d6c')).not.toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/sk-test-9f8e7d6c/);
  });
});

describe('ApiKeys — revoke', () => {
  it('revokes via DELETE and refreshes the list', async () => {
    const user = userEvent.setup();
    let keys = [...EXISTING];
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string }) => {
      if (path.startsWith('/api-keys/') && opts?.method === 'DELETE') {
        keys = [];
        return Promise.resolve({});
      }
      if (path === '/api-keys') return Promise.resolve(keys);
      return Promise.resolve({});
    });
    renderKeys();
    await user.click(await screen.findByRole('button', { name: /revoke store backend/i }));
    await user.click(screen.getByRole('button', { name: /revoke now/i }));
    await waitFor(() => {
      expect(screen.getByText(/no api keys yet/i)).toBeInTheDocument();
    });
  });
});
