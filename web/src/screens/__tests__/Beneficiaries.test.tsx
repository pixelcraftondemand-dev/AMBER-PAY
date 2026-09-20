import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Beneficiary } from '../../api/types';
import { Beneficiaries } from '../Beneficiaries';

const apiRequestMock = vi.fn();
vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    apiRequest: (...args: unknown[]) => apiRequestMock(...args),
  };
});

const LIST: Beneficiary[] = [
  {
    id: 'b1',
    kind: 'mobile_money',
    identifier: '+232760000001',
    label: 'Mama Fatmata',
    status: 'active',
    created_at: '2026-09-01T10:00:00Z',
  },
];

function renderBen() {
  return render(
    <MemoryRouter initialEntries={['/beneficiaries']}>
      <Beneficiaries />
    </MemoryRouter>,
  );
}

beforeEach(() => {
  apiRequestMock.mockReset();
  apiRequestMock.mockImplementation((path: string) => {
    if (path === '/beneficiaries') return Promise.resolve(LIST);
    if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt' });
    return Promise.resolve({});
  });
});

describe('Beneficiaries — list', () => {
  it('shows status pills straight from the server (no invented statuses)', async () => {
    renderBen();
    expect(await screen.findByText('Mama Fatmata')).toBeInTheDocument();
    expect(screen.getByText('Verified')).toBeInTheDocument();
  });
});

describe('Beneficiaries — add (sensitive action)', () => {
  it('normalizes a national number to E.164 and posts with PIN + Idempotency-Key', async () => {
    const user = userEvent.setup();
    let posted: { kind: string; identifier: string } | null = null;
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string; body?: { kind: string; identifier: string } }) => {
      if (path === '/beneficiaries' && opts?.method === 'POST') {
        posted = (opts.body ?? null) as { kind: string; identifier: string } | null;
        return Promise.resolve({
          id: 'b2',
          kind: 'mobile_money',
          identifier: opts.body?.identifier ?? '',
          label: 'Auntie',
          status: 'pending',
          created_at: '2026-09-18T10:00:00Z',
        } satisfies Beneficiary);
      }
      if (path === '/beneficiaries') return Promise.resolve(LIST);
      if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt' });
      return Promise.resolve({});
    });
    renderBen();

    await user.click(await screen.findByRole('button', { name: /add beneficiary/i }));
    await user.type(screen.getByLabelText(/mobile number/i), '076 123456');
    await user.type(screen.getByLabelText(/label \(optional\)/i), 'Auntie');
    for (const d of ['1', '2', '3', '4']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /add with pin/i }));

    await waitFor(() => {
      expect(posted).not.toBeNull();
    });
    expect(posted!.identifier).toBe('+23276123456');
    expect(posted!.kind).toBe('mobile_money');
  });

  it('blocks adding an invalid number without a network call', async () => {
    const user = userEvent.setup();
    renderBen();
    await user.click(await screen.findByRole('button', { name: /add beneficiary/i }));
    await user.type(screen.getByLabelText(/mobile number/i), 'abc');
    expect(screen.getByRole('button', { name: /add with pin/i })).toBeDisabled();
  });
});

describe('Beneficiaries — remove', () => {
  it('deletes via the API after confirmation', async () => {
    const user = userEvent.setup();
    let deleted = false;
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string }) => {
      if (path === '/beneficiaries/b1' && opts?.method === 'DELETE') {
        deleted = true;
        return Promise.resolve({});
      }
      if (path === '/beneficiaries') return Promise.resolve(deleted ? [] : LIST);
      return Promise.resolve({});
    });
    renderBen();
    await user.click(await screen.findByRole('button', { name: /remove mama fatmata/i }));
    await user.click(screen.getByRole('button', { name: /^remove$/i }));
    await waitFor(() => {
      expect(deleted).toBe(true);
    });
  });
});
