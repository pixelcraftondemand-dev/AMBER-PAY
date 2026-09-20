import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Beneficiary, WithdrawalResponse } from '../../api/types';
import { Withdraw } from '../Withdraw';

const apiRequestMock = vi.fn();
vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    apiRequest: (...args: unknown[]) => apiRequestMock(...args),
  };
});

import { ApiError } from '../../api/client';

function renderWithdraw() {
  return render(
    <MemoryRouter initialEntries={['/withdraw']}>
      <Withdraw />
    </MemoryRouter>,
  );
}

const BENEFICIARIES: Beneficiary[] = [
  {
    id: 'b1',
    kind: 'mobile_money',
    identifier: '+232760000001',
    label: 'Mama Fatmata',
    status: 'active',
    created_at: '2026-09-01T10:00:00Z',
  },
  {
    id: 'b2',
    kind: 'mobile_money',
    identifier: '+232760000002',
    status: 'pending',
    created_at: '2026-09-01T10:00:00Z',
  },
];

beforeEach(() => {
  apiRequestMock.mockReset();
  apiRequestMock.mockImplementation((path: string) => {
    if (path === '/beneficiaries') return Promise.resolve(BENEFICIARIES);
    if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt' });
    if (path === '/withdrawals') {
      return Promise.resolve({
        id: 'wd-1',
        status: 'PENDING',
      } satisfies WithdrawalResponse);
    }
    return Promise.resolve({});
  });
});

describe('Withdraw — destination gating', () => {
  it('lists only verified (active) mobile-money destinations and requires a selection', async () => {
    renderWithdraw();
    await waitFor(() => {
      expect(screen.getByText('Mama Fatmata')).toBeInTheDocument();
    });
    // The pending beneficiary must not be listed as payable.
    expect(screen.queryByText('+232760000002')).not.toBeInTheDocument();
    // Continue is disabled until a destination and amount are chosen.
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled();
    await userEvent.click(screen.getByRole('button', { name: /mama fatmata/i }));
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled(); // amount 0
  });

  it('shows the add-destination empty state when no verified destinations exist', async () => {
    apiRequestMock.mockImplementation((path: string) =>
      path === '/beneficiaries' ? Promise.resolve([]) : Promise.resolve({}),
    );
    renderWithdraw();
    await waitFor(() => {
      expect(screen.getByText(/no verified withdrawal destinations/i)).toBeInTheDocument();
    });
    expect(
      screen.getByRole('button', { name: /add a destination/i }),
    ).toBeInTheDocument();
  });
});

describe('Withdraw — submission', () => {
  it('posts to /withdrawals with Pin-Token and Idempotency-Key after PIN entry', async () => {
    const user = userEvent.setup();
    renderWithdraw();
    await waitFor(() => screen.getByText('Mama Fatmata'));
    await user.click(screen.getByRole('button', { name: /mama fatmata/i }));

    await user.click(screen.getByRole('button', { name: '5' }));
    await user.click(screen.getByRole('button', { name: '0' }));
    await user.click(screen.getByRole('button', { name: '0' }));
    await user.click(screen.getByRole('button', { name: '0' }));
    await user.click(screen.getByRole('button', { name: /continue/i }));

    expect(await screen.findByText(/review withdrawal/i)).toBeInTheDocument();
    for (const d of ['1', '2', '3', '4']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /confirm withdrawal/i }));

    await waitFor(() => {
      expect(screen.getByText(/we're confirming your withdrawal/i)).toBeInTheDocument();
    });
    const call = apiRequestMock.mock.calls.find(([p]) => p === '/withdrawals');
    expect(call).toBeTruthy();
    const init = call![1];
    expect(init.pinToken).toBe('pt');
    expect(init.idempotencyKey).toEqual(expect.any(String));
    expect(init.body.destination_phone).toBe('+232760000001');
    expect(init.body.amount_minor).toBe(5000);
  });

  it('stays pending (never failed) when the network drops', async () => {
    const user = userEvent.setup();
    apiRequestMock.mockImplementation((path: string) => {
      if (path === '/beneficiaries') return Promise.resolve(BENEFICIARIES);
      if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt' });
      if (path === '/withdrawals')
        return Promise.reject(new ApiError(0, 'core_api_unavailable', 'unreachable'));
      return Promise.resolve({});
    });
    renderWithdraw();
    await waitFor(() => screen.getByText('Mama Fatmata'));
    await user.click(screen.getByRole('button', { name: /mama fatmata/i }));
    for (const d of ['5', '0', '0', '0']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /continue/i }));
    await screen.findByText(/review withdrawal/i);
    for (const d of ['1', '2', '3', '4']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /confirm withdrawal/i }));

    await waitFor(() => {
      expect(screen.getByText(/withdrawal pending/i)).toBeInTheDocument();
    });
    expect(screen.getByText('PENDING')).toBeInTheDocument();
    expect(screen.queryByText(/couldn't be completed/i)).not.toBeInTheDocument();
  });
});
