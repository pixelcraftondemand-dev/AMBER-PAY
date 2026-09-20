import { apiRequest } from './client';
import type {
  LoginRequest,
  LoginResponse,
  PinVerifyRequest,
  PinVerifyResponse,
  RefreshRequest,
  RefreshResponse,
  RegisterRequest,
} from './types';

export function register(body: RegisterRequest): Promise<LoginResponse> {
  return apiRequest<LoginResponse>('/auth/register', { method: 'POST', body });
}

export function login(body: LoginRequest): Promise<LoginResponse> {
  return apiRequest<LoginResponse>('/auth/login', { method: 'POST', body });
}

export function logout(refreshToken: string): Promise<void> {
  return apiRequest<void>('/auth/logout', {
    method: 'POST',
    body: { refresh_token: refreshToken } satisfies { refresh_token: string },
  });
}

export function refresh(body: RefreshRequest): Promise<RefreshResponse> {
  return apiRequest<RefreshResponse>('/auth/refresh', { method: 'POST', body });
}

export function verifyPin(body: PinVerifyRequest): Promise<PinVerifyResponse> {
  return apiRequest<PinVerifyResponse>('/auth/pin/verify', { method: 'POST', body });
}

export function setPin(pin: string, otp: string): Promise<void> {
  return apiRequest<void>('/auth/pin/set', { method: 'POST', body: { pin, otp } });
}

export function requestOtp(purpose: string): Promise<void> {
  return apiRequest<void>('/auth/otp/request', { method: 'POST', body: { purpose } });
}

export function verifyOtp(purpose: string, code: string): Promise<void> {
  return apiRequest<void>('/auth/otp/verify', { method: 'POST', body: { purpose, code } });
}

export function resetPassword(body: {
  email: string;
  otp: string;
  new_password: string;
}): Promise<void> {
  return apiRequest<void>('/auth/password/reset', { method: 'POST', body });
}
