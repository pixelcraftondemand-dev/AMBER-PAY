import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { KycStatus } from '../../api/types';
import { Kyc } from '../Kyc';

const apiRequestMock = vi.fn();
vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    apiRequest: (...args: unknown[]) => apiRequestMock(...args),
  };
});

function renderKyc() {
  return render(
    <MemoryRouter initialEntries={['/kyc']}>
      <Kyc />
    </MemoryRouter>,
  );
}

const UNVERIFIED: KycStatus = {
  status: 'unverified',
  documents: [],
};

const PENDING: KycStatus = {
  status: 'pending',
  id_number_masked: '****-1234',
  documents: [
    {
      id: 'd1',
      kind: 'id_document',
      status: 'review',
      uploaded_at: '2026-09-15T10:00:00Z',
    },
  ],
};

beforeEach(() => {
  apiRequestMock.mockReset();
});

describe('Kyc — status rendering', () => {
  it('shows pending status with masked ID and document list', async () => {
    apiRequestMock.mockResolvedValue(PENDING);
    renderKyc();
    expect(await screen.findByText(/verification in progress/i)).toBeInTheDocument();
    expect(screen.getByText(/id ending \*\*\*\*-1234/i)).toBeInTheDocument();
    expect(screen.getByText('id document')).toBeInTheDocument();
    // No editable form while pending.
    expect(screen.queryByLabelText(/id number/i)).not.toBeInTheDocument();
  });
});

describe('Kyc — submission', () => {
  it('submits id_type + id_number via PUT and refreshes', async () => {
    let current = UNVERIFIED;
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string }) => {
      if (path === '/kyc' && opts?.method === 'PUT') {
        current = PENDING;
        return Promise.resolve(PENDING);
      }
      if (path === '/kyc') return Promise.resolve(current);
      return Promise.resolve({});
    });
    renderKyc();
    await screen.findByText(/verify your identity/i);

    await userEvent.type(screen.getByLabelText(/id number/i), 'NID-998877');
    await userEvent.click(screen.getByRole('button', { name: /submit for verification/i }));

    await waitFor(() => {
      expect(screen.getByText(/verification in progress/i)).toBeInTheDocument();
    });
    const put = apiRequestMock.mock.calls.find(
      ([p, o]) => p === '/kyc' && (o as { method?: string } | undefined)?.method === 'PUT',
    );
    expect(put).toBeTruthy();
    expect((put![1] as { body: { id_number: string } }).body.id_number).toBe('NID-998877');
  });

  it('uploads a document as multipart with a boundary, not JSON', async () => {
    apiRequestMock.mockImplementation((path: string, opts?: { method?: string; formData?: FormData }) => {
      if (path === '/kyc/documents' && opts?.method === 'POST') return Promise.resolve({});
      if (path === '/kyc') return Promise.resolve(UNVERIFIED);
      return Promise.resolve({});
    });
    renderKyc();
    await screen.findByText(/verify your identity/i);

    const file = new File(['fake-image'], 'id.png', { type: 'image/png' });
    const input = document.querySelector('input[type="file"]') as HTMLInputElement;
    await userEvent.upload(input, file);
    await userEvent.click(screen.getByRole('button', { name: /upload document/i }));

    await waitFor(() => {
      expect(screen.getByText('Document uploaded.')).toBeInTheDocument();
    });
    const call = apiRequestMock.mock.calls.find(([p]) => p === '/kyc/documents');
    expect(call).toBeTruthy();
    const init = call![1] as { formData?: FormData; body?: unknown };
    expect(init.formData).toBeInstanceOf(FormData);
    expect(init.body).toBeUndefined();
  });
});
