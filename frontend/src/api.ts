import Keycloak from 'keycloak-js';

export const session = new Keycloak({
  url: import.meta.env.VITE_KEYCLOAK_URL || 'http://localhost:8081',
  realm: 'trackwaypay',
  clientId: 'trackwaypay-dashboard',
});

let sessionReady: Promise<boolean> | undefined;
export const initializeSession = () => sessionReady ??= session.init({ pkceMethod: 'S256', checkLoginIframe: false });
export const signIn = (idpHint?: 'google') => session.login({
  redirectUri: window.location.origin + '/dashboard', idpHint,
});
export const registerDemo = () => session.register({ redirectUri: window.location.origin + '/dashboard' });
export const signOut = () => session.logout({
  redirectUri: window.location.origin + '/',
  logoutMethod: 'POST',
});

export const statuses = ['AUTHORIZED', 'CAPTURED', 'SETTLED', 'REFUNDED', 'CANCELLED', 'DECLINED'] as const;
export type Status = typeof statuses[number];
export type Payment = { id: string; orderReference: string; amountPaise: number; status: Status };
export type PaymentSummary = Payment & { createdAt: string };
export type PaymentDetails = {
  payment: Payment;
  timeline: { status: Status; at: string }[];
  ledger: {
    account: string; side: 'DEBIT' | 'CREDIT'; amountPaise: number;
    journalKind: 'CAPTURE' | 'SETTLEMENT' | 'REFUND';
  }[];
};
export type Outcome = 'APPROVE' | 'DECLINE' | 'TIMEOUT_AFTER_AUTHORIZATION';
export type PaymentInput = { orderReference: string; amountPaise: number; outcome: Outcome };
export type Operation = 'capture' | 'cancel' | 'refund';

export class ApiError extends Error {
  constructor(public status: number) {
    super({
      400: 'Check the payment amount and order reference.',
      401: 'Your session expired. Sign in again.',
      404: 'This payment is no longer available.',
      409: 'The payment has changed. Refresh its status and try again.',
      429: 'Payment request limit reached. Wait a moment and retry.',
      503: 'Payment writes are temporarily unavailable. Retry shortly.',
      504: 'The payment response timed out. Retry this request to recover its result.',
    }[status] || 'The server could not complete the request. Please retry.');
  }
}

export async function merchantRequest<T>(path: string, options: RequestInit = {}): Promise<T> {
  await session.updateToken(20).catch(() => { throw new ApiError(401); });
  if (!session.token) throw new ApiError(401);
  const headers = new Headers(options.headers);
  headers.set('Authorization', 'Bearer ' + session.token);
  if (options.body) headers.set('Content-Type', 'application/json');
  const response = await fetch(path, { ...options, headers });
  if (!response.ok) throw new ApiError(response.status);
  if (response.status === 202) return undefined as T;
  return response.json() as Promise<T>;
}

function request<T>(path = '', options?: RequestInit) {
  return merchantRequest<T>('/api/payments' + path, options);
}

export const listPayments = (signal?: AbortSignal) => request<PaymentSummary[]>('', { signal });
export const getPayment = (id: string, signal?: AbortSignal) => request<PaymentDetails>('/' + id, { signal });
export const authorize = (payment: PaymentInput, key: string) =>
  request<Payment>('', { method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify(payment) });
export const updatePayment = (id: string, operation: Operation, key: string) =>
  request<Payment>('/' + id + '/' + operation, { method: 'POST', headers: { 'Idempotency-Key': key } });
export type Notification = {
  eventId: number;
  paymentStatus: Status;
  state: 'PENDING' | 'DELIVERED' | 'FAILED';
  attempts: number;
  lastHttpStatus: number | null;
  receivedAt: string | null;
};
export const listNotifications = (id: string, signal?: AbortSignal) =>
  request<Notification[]>('/' + id + '/notifications', { signal });
export const replayNotification = (id: string, eventId: number) =>
  request<void>('/' + id + '/notifications/' + eventId + '/replay', { method: 'POST' });

export async function streamPayments(signal: AbortSignal, onChange: () => void) {
  await session.updateToken(20);
  const response = await fetch('/api/payments/stream', {
    headers: { Authorization: 'Bearer ' + session.token, Accept: 'text/event-stream' }, signal,
  });
  if (!response.ok || !response.body) throw new ApiError(response.status);
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let pending = '';
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) return;
      pending += value;
      let separator: RegExpMatchArray | null;
      while ((separator = pending.match(/\r?\n\r?\n/))) {
        const end = separator.index!;
        if (pending.slice(0, end).split(/\r?\n/).some(line => line === 'event:payments-changed')) onChange();
        pending = pending.slice(end + separator[0].length);
      }
    }
  } finally {
    reader.releaseLock();
  }
}
