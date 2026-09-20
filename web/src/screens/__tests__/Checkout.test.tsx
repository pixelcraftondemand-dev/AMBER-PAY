import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Checkout } from '../../api/types';
import { CheckoutScreen } from '../Checkout';

const apiRequestMock = vi.fn();
vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    apiRequest: (...args: unknown[]) => apiRequestMock(...args),
  };
});

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path="/checkout/:id" element={<CheckoutScreen />} />
      </Routes>
    </MemoryRouter>,
  );
}

const PENDING_CHECKOUT: Checkout = {
  id: 'co-1',
  status: 'PENDING',
  merchant_name: 'Freetown Mart',
  amount_minor: 15_000,
  currency: 'SLE',
  fee_minor: 75,
  total_minor: 15_075,
  description: 'Order #42',
  expires_at: new Date(Date.now() + 15 * 60_000).toISOString(),
};

beforeEach(() => {
  apiRequestMock.mockReset();
});

describe('Checkout — verified breakdown', () => {
  it('shows merchant, amount, fee, and total from the server before any authorization', async () => {
    apiRequestMock.mockResolvedValue(PENDING_CHECKOUT);
    renderAt('/checkout/co-1');

    expect(await screen.findByText('Freetown Mart')).toBeInTheDocument();
    expect(screen.getByText('SLE 150.00')).toBeInTheDocument();
    expect(screen.getByText('SLE 0.75')).toBeInTheDocument();
    expect(screen.getByText('SLE 150.75')).toBeInTheDocument();
    // No payment form until the buyer opts in.
    expect(screen.queryByRole('button', { name: /pay now/i })).not.toBeInTheDocument();
  });

  it('renders expired checkouts with no payment option', async () => {
    apiRequestMock.mockResolvedValue({
      ...PENDING_CHECKOUT,
      status: 'EXPIRED',
    } satisfies Checkout);
    renderAt('/checkout/co-1');
    expect(await screen.findByText(/expired/i)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /review and pay/i })).not.toBeInTheDocument();
  });
});

describe('Checkout — confirm', () => {
  it('verifies PIN then posts the confirm with Pin-Token and Idempotency-Key', async () => {
    const user = userEvent.setup();
    apiRequestMock.mockImplementation((path: string) => {
      if (path === '/checkouts/co-1') return Promise.resolve(PENDING_CHECKOUT);
      if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt-9' });
      if (path === '/checkouts/co-1/confirm') {
        return Promise.resolve({ payment_id: 'pay-1', status: 'COMPLETED' });
      }
      return Promise.resolve({});
    });
    renderAt('/checkout/co-1');

    await user.click(await screen.findByRole('button', { name: /review and pay/i }));
    for (const d of ['1', '2', '3', '4']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /pay now/i }));

    await waitFor(() => {
      expect(screen.getByText(/payment authorized/i)).toBeInTheDocument();
    });
    const confirmCall = apiRequestMock.mock.calls.find(([p]) => p === '/checkouts/co-1/confirm');
    expect(confirmCall).toBeTruthy();
    expect(confirmCall![1].pinToken).toBe('pt-9');
    expect(confirmCall![1].idempotencyKey).toEqual(expect.any(String));
  });

  it('keeps the checkout viewable (not failed) when the confirm outcome is unknown', async () => {
    const user = userEvent.setup();
    apiRequestMock.mockImplementation((path: string) => {
      if (path === '/checkouts/co-1') return Promise.resolve(PENDING_CHECKOUT);
      if (path === '/auth/pin/verify') return Promise.resolve({ pin_token: 'pt-9' });
      if (path === '/checkouts/co-1/confirm') {
        return Promise.reject(new (Error as unknown as { new (s: string): Error })('network'));
      }
      return Promise.resolve({});
    });
    renderAt('/checkout/co-1');
    await user.click(await screen.findByRole('button', { name: /review and pay/i }));
    for (const d of ['1', '2', '3', '4']) {
      await user.click(screen.getByRole('button', { name: d }));
    }
    await user.click(screen.getByRole('button', { name: /pay now/i }));
    await waitFor(() => {
      expect(screen.queryByText(/payment authorized/i)).not.toBeInTheDocument();
      expect(screen.queryByText(/couldn't be completed/i)).not.toBeInTheDocument();
    });
  });
});
