// API types per docs/api.md. Amounts are ALWAYS integer minor units
// (e.g. 1500 = SLE 15.00); the client only formats them for display.

export type Currency = 'SLE' | 'USD';

export interface Wallet {
  id: string;
  currency: Currency;
  /** Σ wallet entries — the unencumbered amount (server-authoritative). */
  available_minor: number;
  /** Σ open holds against this wallet. */
  held_minor: number;
  /** available + held. */
  total_minor: number;
  status: string;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface LoginResponse {
  access_token: string;
  refresh_token: string;
}

export interface RefreshRequest {
  refresh_token: string;
}

export interface RefreshResponse {
  access_token: string;
  refresh_token: string;
}

export interface RegisterRequest {
  email: string;
  phone: string;
  full_name: string;
  password: string;
}

/** POST /v1/auth/pin/verify → short-lived pin_token (TTL 2 min) used as the
 *  `Pin-Token` header on transaction-confirm endpoints (docs/api.md §1). */
export interface PinVerifyRequest {
  pin: string;
}

export interface PinVerifyResponse {
  pin_token: string;
}

export interface TransferRequest {
  recipient_email_or_phone: string;
  amount_minor: number;
  currency: Currency;
  note?: string;
}

export interface TransferResponse {
  id: string;
  status: string;
  journal_id?: string;
  /** Fee charged to the payer (minor units), as computed by the ledger. */
  fee_minor?: number;
  /** Government transaction tax collected from the payer (e.g. e-levy),
   *  minor units — never part of the platform's fee. */
  tax_minor?: number;
  total_minor?: number;
}

/** POST /v1/topups — wallet-funded mobile-money top-up (docs/api.md §6). */
export interface TopupRequest {
  rail: string;
  destination_phone: string;
  amount_minor: number;
  currency: Currency;
}

export interface TopupResponse {
  id: string;
  status: string;
  rail_reference?: string;
  /** What to do on the phone, e.g. "Dial *715*1*12345# … and approve". */
  payer_instruction?: string;
  failure_reason?: string;
}

/** One line of a wallet statement — mirrors ledger gRPC `ListEntries.Entry`
 *  (ledger/proto/ledger.proto). A journal can produce up to two entries on the
 *  same wallet (e.g. a p2p debit and its fee debit), so (journal_id, direction)
 *  is the natural row identity. */
export interface StatementEntry {
  entry_id: string;
  journal_id: string;
  journal_type: string;
  direction: 'debit' | 'credit' | string;
  amount_minor: number;
  currency: Currency | string;
  /** RFC 3339 timestamp. */
  created_at: string;
}

export interface StatementPage {
  entries: StatementEntry[];
  /** Opaque cursor; empty string = no more pages. */
  next_page_token: string;
}

/** problem+json error contract (docs/api.md). */
export interface ApiErrorBody {
  error: {
    code: string;
    message: string;
    field?: string;
    request_id: string;
  };
}

/** Verified identity claims carried by the access token (docs/authentication.md
 *  §2). Read client-side for display only — never for authorization, which is
 *  always server-side. */
export interface Identity {
  sub: string;
  email?: string;
  name?: string;
  exp?: number;
}

// ------------------------------------------------------------------
// Beneficiaries (docs/api.md §13)
// ------------------------------------------------------------------

export type BeneficiaryKind = 'anbarrpay' | 'mobile_money';

export type BeneficiaryStatus = 'pending' | 'active' | 'blocked' | string;

export interface Beneficiary {
  id: string;
  kind: BeneficiaryKind;
  identifier: string;
  label?: string;
  status: BeneficiaryStatus;
  created_at: string;
  cooling_off_until?: string;
}

export interface BeneficiaryInput {
  kind: BeneficiaryKind;
  identifier: string;
  label?: string;
}

// ------------------------------------------------------------------
// Withdrawals (docs/api.md §14)
// ------------------------------------------------------------------

export interface WithdrawalRequest {
  destination_phone: string;
  amount_minor: number;
  currency: Currency;
}

export interface WithdrawalResponse {
  id: string;
  status: string;
  hold_id?: string;
  rail_reference?: string;
  failure_reason?: string;
}

// ------------------------------------------------------------------
// Payment links / QR + buyer checkout (docs/api.md §15/§16)
// ------------------------------------------------------------------

export interface PaymentLinkInput {
  amount_minor?: number;
  currency: Currency;
  description: string;
  expires_in_s?: number;
  single_use?: boolean;
}

export interface PaymentLink {
  id: string;
  url: string;
  status: string;
  amount_minor?: number;
  currency?: Currency;
  description?: string;
  created_at?: string;
}

/** GET /v1/pay/{linkId} — public resolution, no auth. */
export interface PayLinkResolved {
  merchant_name: string;
  amount_minor?: number;
  currency: Currency;
  description?: string;
  status: string;
  expires_at?: string;
}

/** POST /v1/pay/{linkId}/pay and POST /v1/checkouts/{id}/confirm. */
export interface PayResponse {
  payment_id: string;
  status: string;
}

/** GET /v1/checkouts/{id} — buyer-visible projection (docs/api.md §16). */
export interface Checkout {
  id: string;
  status: string;
  merchant_name: string;
  amount_minor: number;
  currency: Currency;
  fee_minor?: number;
  total_minor?: number;
  description?: string;
  expires_at?: string;
}

// ------------------------------------------------------------------
// Disputes (docs/api.md §17)
// ------------------------------------------------------------------

export type DisputeStatus =
  | 'OPEN'
  | 'UNDER_REVIEW'
  | 'WAITING_FOR_USER'
  | 'RESOLVED_CUSTOMER_WINS'
  | 'RESOLVED_MERCHANT_WINS'
  | 'REJECTED'
  | 'CANCELLED'
  | string;

export interface Dispute {
  id: string;
  case_number: string;
  transaction_id: string;
  reason: string;
  explanation?: string;
  status: DisputeStatus;
  created_at: string;
  updated_at?: string;
}

export interface DisputeMessage {
  id: string;
  author: 'user' | 'anbarrpay' | string;
  body: string;
  created_at: string;
}

export interface DisputeDetail extends Dispute {
  messages: DisputeMessage[];
}

// ------------------------------------------------------------------
// Account security: freeze, devices, sessions (docs/api.md §18)
// ------------------------------------------------------------------

export interface DeviceRecord {
  id: string;
  label: string;
  created_at: string;
  last_seen_at?: string;
  current: boolean;
}

export interface SessionRecord {
  id: string;
  device_id?: string;
  created_at: string;
  last_seen_at?: string;
  /** Truncated/prefixed IP for display only (privacy minimization). */
  ip_prefix?: string;
  current: boolean;
}

// ------------------------------------------------------------------
// API keys (docs/api.md §19) — the secret exists only in the POST
// response; list responses never include it.
// ------------------------------------------------------------------

export interface ApiKeyRecord {
  id: string;
  label: string;
  scopes: string[];
  created_at: string;
  last_used_at?: string;
  status: string;
}

export interface ApiKeyCreated extends ApiKeyRecord {
  /** Shown once, immediately (docs/ux-flows.md §3.6). Never persisted. */
  secret: string;
}

export interface ApiKeyRotated {
  id: string;
  secret: string;
  retire_at?: string;
}

// ------------------------------------------------------------------
// Business accounts & approvals (docs/api.md §20)
// ------------------------------------------------------------------

export type BusinessRole = 'owner' | 'admin' | 'member' | string;

export interface BusinessMember {
  user_id: string;
  name?: string;
  email?: string;
  role: BusinessRole;
  status: string;
}

export interface BusinessApproval {
  id: string;
  created_by_name?: string;
  amount_minor: number;
  currency: Currency;
  recipient: string;
  note?: string;
  status: 'PENDING_APPROVAL' | 'APPROVED' | 'REJECTED' | 'EXECUTED' | string;
  created_at: string;
}

// ------------------------------------------------------------------
// Support tickets (docs/api.md §21)
// ------------------------------------------------------------------

export interface SupportTicket {
  id: string;
  subject: string;
  category?: string;
  status: 'OPEN' | 'IN_PROGRESS' | 'RESOLVED' | string;
  created_at: string;
  updated_at?: string;
}

export interface SupportMessage {
  id: string;
  author: 'user' | 'support' | string;
  body: string;
  created_at: string;
}

export interface SupportTicketDetail extends SupportTicket {
  messages: SupportMessage[];
}

// ------------------------------------------------------------------
// Merchant summary (docs/api.md §22)
// ------------------------------------------------------------------

export interface MerchantSummary {
  settled_minor: number;
  pending_minor: number;
  currency: Currency;
  open_checkouts: number;
  recent_checkouts: Checkout[];
}

// ------------------------------------------------------------------
// Identity (docs/api.md §23)
// ------------------------------------------------------------------

export interface MeResponse {
  id: string;
  email?: string;
  phone?: string;
  full_name: string;
  kyc_status: 'unverified' | 'pending' | 'verified' | 'rejected' | string;
  account_status: string;
  frozen: boolean;
}

// ------------------------------------------------------------------
// Money requests — receive money (docs/api.md §24)
// ------------------------------------------------------------------

export type MoneyRequestDirection = 'incoming' | 'outgoing' | string;

export interface MoneyRequest {
  id: string;
  direction: MoneyRequestDirection;
  counterparty: string;
  amount_minor: number;
  currency: Currency;
  note?: string;
  status: 'PENDING' | 'FULFILLED' | 'DECLINED' | 'CANCELLED' | string;
  created_at: string;
}

// ------------------------------------------------------------------
// KYC (docs/api.md §2)
// ------------------------------------------------------------------

export interface KycStatus {
  status: 'unverified' | 'pending' | 'verified' | 'rejected' | string;
  id_type?: string;
  id_number_masked?: string;
  rejection_reason?: string;
  documents: KycDocument[];
}

export interface KycDocument {
  id: string;
  kind: string;
  status: string;
  uploaded_at: string;
}

// ------------------------------------------------------------------
// Auth session — in-memory token pair (lib/session.ts). Never persisted to
// localStorage: XSS-proof-by-design until the real token storage lands with
// the Core API (docs/authentication.md §3).
// ------------------------------------------------------------------

export interface AuthTokens {
  access_token: string;
  refresh_token: string;
}
