import { createRoot } from 'react-dom/client';
import { useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import {
  ArrowDownUp, BookOpen, Check, ChevronRight, CircleHelp, CreditCard, Landmark, LogOut,
  Plus, ReceiptText, RefreshCw, Search, X,
} from 'lucide-react';

import {
  ApiError, authorize, getPayment, listNotifications, listPayments, replayNotification,
  session, sessionReady, signIn, signOut, statuses, streamPayments, updatePayment,
} from './api';
import type { Notification, Operation, Outcome, PaymentDetails, PaymentInput, PaymentSummary, Status } from './api';
import './styles.css';

type View = 'Payments' | 'Settlements' | 'Ledger';
const navigation = [
  { title: 'Payments', icon: CreditCard },
  { title: 'Settlements', icon: Landmark },
  { title: 'Ledger', icon: BookOpen },
] as const;
const labels: Record<Status, string> = {
  AUTHORIZED: 'Authorized', CAPTURED: 'Captured', SETTLED: 'Settled', REFUNDED: 'Refunded',
  CANCELLED: 'Cancelled', DECLINED: 'Declined',
};
const operationLabels: Record<Operation, string> = { capture: 'Capture', cancel: 'Cancel', refund: 'Refund' };
const currency = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });
const dateFormat = new Intl.DateTimeFormat('en-IN', { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
const money = (paise: number) => currency.format(paise / 100);
const formatDate = (value: string) => dateFormat.format(new Date(value));
const readable = (value: string) => value.toLowerCase().replaceAll('_', ' ').replace(/^./, char => char.toUpperCase());
const errorMessage = (error: unknown) => error instanceof ApiError ? error.message : 'Connection interrupted. Please retry.';

function Brand() {
  return <div className="brand"><span className="brand-icon"><ArrowDownUp size={19} strokeWidth={2.5}/></span>TrackwayPay</div>;
}

function Badge({ status }: { status: Status }) {
  return <span className={'badge ' + status.toLowerCase()}>{labels[status]}</span>;
}

function Dialog({ title, children, onClose, locked = false }: {
  title: string; children: ReactNode; onClose: () => void; locked?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => { dialog.current?.showModal(); }, []);
  return <dialog ref={dialog} onCancel={event => { event.preventDefault(); if (!locked) onClose(); }}>
    <div className="dialog-header">
      <h2>{title}</h2>
      <button type="button" className="icon-button" aria-label="Close dialog" onClick={onClose} disabled={locked}><X size={19}/></button>
    </div>
    {children}
  </dialog>;
}

function CreatePayment({ onClose, onCreated }: { onClose: () => void; onCreated: (id: string) => void }) {
  const [orderReference, setOrderReference] = useState('');
  const [amount, setAmount] = useState('');
  const [outcome, setOutcome] = useState<Outcome>('APPROVE');
  const [busy, setBusy] = useState(false);
  const [retry, setRetry] = useState<{ input: PaymentInput; key: string }>();
  const [message, setMessage] = useState('');

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    const normalized = amount.trim();
    const [rupees, fraction = ''] = normalized.split('.');
    const paise = /^\d{1,14}(\.\d{1,2})?$/.test(normalized)
      ? Number(BigInt(rupees) * 100n + BigInt(fraction.padEnd(2, '0')))
      : 0;
    if (!retry && (paise <= 0 || !Number.isSafeInteger(paise))) {
      setMessage('Enter a positive INR amount with up to two decimal places.');
      return;
    }
    if (!orderReference.trim()) { setMessage('Enter an order reference.'); return; }
    const pending = retry ?? { input: { orderReference: orderReference.trim(), amountPaise: paise, outcome }, key: crypto.randomUUID() };
    setBusy(true);
    setMessage('');
    try {
      const payment = await authorize(pending.input, pending.key);
      onCreated(payment.id);
    } catch (error) {
      if (!(error instanceof ApiError) || error.status >= 500 || error.status === 429) setRetry(pending);
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  }

  return <Dialog title="Create payment" onClose={onClose} locked={busy}>
    <form className="payment-form" onSubmit={submit}>
      <label>Order reference<input required maxLength={100} value={orderReference} placeholder="ORD-1042" disabled={busy || !!retry}
        onChange={event => setOrderReference(event.target.value)}/></label>
      <label>Amount in INR<input required inputMode="decimal" value={amount} placeholder="1000.00" disabled={busy || !!retry}
        onChange={event => setAmount(event.target.value)}/></label>
      <label>Simulator response<select value={outcome} disabled={busy || !!retry} onChange={event => setOutcome(event.target.value as Outcome)}>
        <option value="APPROVE">Approve</option><option value="DECLINE">Decline</option>
        <option value="TIMEOUT_AFTER_AUTHORIZATION">Timeout after authorization</option>
      </select></label>
      {message && <p className="notice" role="alert">{message}</p>}
      <div className="dialog-actions"><button type="button" className="secondary" onClick={onClose} disabled={busy}>Close</button>
        <button className="primary" disabled={busy}>{busy ? 'Submitting…' : retry ? 'Retry same request' : 'Authorize payment'}</button></div>
    </form>
  </Dialog>;
}

function PaymentPanel({ details, notifications, close, onAction, onRefresh }: {
  details: PaymentDetails; notifications: Notification[]; close: () => void;
  onAction: (operation: Operation) => void; onRefresh: () => void;
}) {
  const { payment, timeline, ledger } = details;
  const [replaying, setReplaying] = useState<number>();
  const [replayError, setReplayError] = useState('');

  async function replay(eventId: number) {
    setReplaying(eventId);
    setReplayError('');
    try {
      await replayNotification(payment.id, eventId);
      onRefresh();
    } catch (error) {
      setReplayError(errorMessage(error));
    } finally {
      setReplaying(undefined);
    }
  }
  return <aside className="panel" aria-label="Payment details">
    <div className="panel-top"><span>Payment details</span><button className="icon-button" aria-label="Close payment details" onClick={close}><X size={18}/></button></div>
    <div className="panel-inner">
      <div className="amount-row"><strong>{money(payment.amountPaise)}</strong><Badge status={payment.status}/></div>
      <div className="payment-reference">{payment.orderReference}</div>
      <div className="payment-id" title={payment.id}>{payment.id}</div>
      {(payment.status === 'AUTHORIZED' || payment.status === 'SETTLED' || payment.status === 'CAPTURED') &&
        <div className="payment-actions">
          {payment.status === 'AUTHORIZED' ? <>
            <button className="primary compact" onClick={() => onAction('capture')}>Capture</button>
            <button className="secondary compact" onClick={() => onAction('cancel')}>Cancel authorization</button>
          </> : <button className="secondary compact" onClick={() => onAction('refund')}>Issue refund</button>}
        </div>}
      <section className="panel-section">
        <h3>Activity</h3>
        <ol className="timeline">
          {timeline.map(event => <li key={event.status}><span className="timeline-mark"><Check size={13}/></span>
            <strong>{labels[event.status]}</strong><time dateTime={event.at}>{formatDate(event.at)}</time></li>)}
        </ol>
      </section>
      <section className="panel-section">
        <h3>Ledger entries</h3>
        {ledger.length ? <div className="ledger-entries">
          {ledger.map(entry => <div className="posting" key={entry.journalKind + entry.side}>
            <span><strong>{readable(entry.account)}</strong><small>{readable(entry.journalKind)} · {readable(entry.side)}</small></span>
            <span>{money(entry.amountPaise)}</span>
          </div>)}
        </div> : <p className="muted">Entries appear after capture.</p>}
      </section>
      <section className="panel-section">
        <h3>Webhook deliveries</h3>
        {notifications.length === 0 ? <p className="muted">No delivery events for this payment.</p> : <div className="ledger-entries">
          {notifications.map(notification => <div className="posting" key={notification.eventId}>
            <span><strong>{labels[notification.paymentStatus]}</strong>
              <small>{readable(notification.state)} · {notification.attempts} {notification.attempts === 1 ? 'attempt' : 'attempts'}
                {notification.lastHttpStatus ? ' · HTTP ' + notification.lastHttpStatus : ''}</small>
              {notification.receivedAt && <small>{notification.paymentStatus === 'CAPTURED'
                ? 'Demo store received capture and marked order paid'
                : 'Demo store received ' + labels[notification.paymentStatus].toLowerCase()}</small>}</span>
            {notification.state === 'FAILED' && <button className="secondary compact" disabled={replaying !== undefined}
              onClick={() => void replay(notification.eventId)}>{replaying === notification.eventId ? 'Queuing…' : 'Replay'}</button>}
          </div>)}
        </div>}
        {replayError && <p className="notice" role="alert">{replayError}</p>}
      </section>
    </div>
  </aside>;
}

function Dashboard() {
  const [view, setView] = useState<View>('Payments');
  const [items, setItems] = useState<PaymentSummary[]>([]);
  const [selected, setSelected] = useState<string>();
  const [details, setDetails] = useState<PaymentDetails>();
  const [notifications, setNotifications] = useState<Notification[]>([]);
  const [revision, setRevision] = useState(0);
  const refreshDetail = useCallback(() => setRevision(value => value + 1), []);
  const [status, setStatus] = useState('');
  const [search, setSearch] = useState('');
  const [loading, setLoading] = useState(true);
  const [detailLoading, setDetailLoading] = useState(false);
  const [error, setError] = useState('');
  const [detailError, setDetailError] = useState('');
  const [creating, setCreating] = useState(false);
  const [operation, setOperation] = useState<Operation>();
  const [busy, setBusy] = useState(false);
  const [operationError, setOperationError] = useState('');
  const pendingOperations = useRef(new Map<string, string>());
  const requestGeneration = useRef(0);

  const refresh = useCallback(async (signal?: AbortSignal) => {
    const generation = ++requestGeneration.current;
    try {
      const updated = await listPayments(signal);
      if (signal?.aborted || generation !== requestGeneration.current) return;
      setItems(updated);
      setError('');
    } catch (failure) {
      if (!signal?.aborted && generation === requestGeneration.current) setError(errorMessage(failure));
    } finally {
      if (!signal?.aborted && generation === requestGeneration.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    void refresh(controller.signal);
    let reconnect: number | undefined;
    const onChange = () => { void refresh(controller.signal); refreshDetail(); };
    async function connect() {
      try {
        await streamPayments(controller.signal, onChange);
      } catch {
        // The next connection refreshes the merchant's snapshot.
      }
      if (!controller.signal.aborted) {
        onChange();
        reconnect = window.setTimeout(() => void connect(), 5000);
      }
    }
    void connect();
    return () => { controller.abort(); window.clearTimeout(reconnect); };
  }, [refresh, refreshDetail]);

  const selectedStatus = items.find(item => item.id === selected)?.status;
  useEffect(() => {
    if (!selected) return;
    const controller = new AbortController();
    setDetailLoading(true);
    setDetailError('');
    Promise.all([getPayment(selected, controller.signal), listNotifications(selected, controller.signal)])
      .then(([payment, deliveries]) => {
        if (!controller.signal.aborted) { setDetails(payment); setNotifications(deliveries); }
      })
      .catch(failure => { if (!controller.signal.aborted) setDetailError(errorMessage(failure)); })
      .finally(() => { if (!controller.signal.aborted) setDetailLoading(false); });
    return () => controller.abort();
  }, [selected, selectedStatus, revision]);

  async function confirm() {
    if (!operation || !selected || busy) return;
    const request = selected + ':' + operation;
    const key = pendingOperations.current.get(request) ?? crypto.randomUUID();
    pendingOperations.current.set(request, key);
    setOperationError('');
    setBusy(true);
    try {
      const payment = await updatePayment(selected, operation, key);
      pendingOperations.current.delete(request);
      setItems(current => current.map(item => item.id === payment.id ? { ...item, status: payment.status } : item));
      setOperation(undefined);
      await refresh();
    } catch (failure) {
      if (failure instanceof ApiError && failure.status < 500 && failure.status !== 429) {
        pendingOperations.current.delete(request);
      }
      setOperationError(errorMessage(failure));
      void refresh();
    } finally {
      setBusy(false);
    }
  }

  const visible = items.filter(item => {
    if (view === 'Settlements' && !['CAPTURED', 'SETTLED'].includes(item.status)) return false;
    if (view === 'Ledger' && !['CAPTURED', 'SETTLED', 'REFUNDED'].includes(item.status)) return false;
    return (!status || item.status === status) &&
      (item.orderReference + ' ' + item.id).toLowerCase().includes(search.trim().toLowerCase());
  });
  const selectedDetails = details?.payment.id === selected ? details : undefined;
  const pending = items.filter(item => item.status === 'CAPTURED');
  const settled = items.filter(item => item.status === 'SETTLED');

  function changeView(next: View) {
    setView(next);
    setStatus('');
    setSearch('');
    setSelected(undefined);
  }

  return <div className="workspace">
    <aside className="sidebar">
      <Brand/>
      <div className="merchant"><span className="avatar">{(session.tokenParsed?.preferred_username as string || 'M').slice(0, 1).toUpperCase()}</span>
        <div><strong>{session.tokenParsed?.name as string || 'Demo merchant'}</strong><span>Merchant account</span></div>
      </div>
      <nav aria-label="Merchant workspace">
        {navigation.map(({ title, icon: Icon }) =>
          <button key={title} className={title === view ? 'nav-active' : ''} aria-current={title === view ? 'page' : undefined}
            onClick={() => changeView(title)}><Icon size={18}/>{title}</button>)}
      </nav>
      <div className="sidebar-footer"><span className="sandbox"><span/> Sandbox</span><button className="signout" onClick={() => void signOut()}><LogOut size={17}/>Sign out</button></div>
    </aside>
    <main>
      <header className="page-header"><h1>{view}</h1><button className="primary" onClick={() => setCreating(true)}><Plus size={18}/> Create payment</button></header>
      <section className="metrics" aria-label="Recent payment totals">
        <article><CreditCard size={19}/><div><span>Recent payments</span><strong>{loading ? '—' : items.length}</strong></div></article>
        <article><ReceiptText size={19}/><div><span>Pending settlement</span><strong>{loading ? '—' : money(pending.reduce((sum, item) => sum + item.amountPaise, 0))}</strong></div></article>
        <article><Landmark size={19}/><div><span>Currently settled</span><strong>{loading ? '—' : money(settled.reduce((sum, item) => sum + item.amountPaise, 0))}</strong></div></article>
      </section>
      <div className={'content' + (selected ? ' has-panel' : '')}>
        <section className="list" aria-label={view + ' list'}>
          <div className="table-toolbar">
            <label className="search"><Search size={17}/><input aria-label="Search payments" value={search}
              placeholder="Search order reference or payment ID" onChange={event => setSearch(event.target.value)}/></label>
            <select aria-label="Filter payment status" value={status} onChange={event => setStatus(event.target.value)}>
              <option value="">All statuses</option>
              {statuses.filter(value => view === 'Payments' ||
                (view === 'Settlements' ? ['CAPTURED', 'SETTLED'] : ['CAPTURED', 'SETTLED', 'REFUNDED']).includes(value))
                .map(value => <option value={value} key={value}>{labels[value]}</option>)}
            </select>
            <button className="icon-button refresh" type="button" aria-label="Refresh payments" onClick={() => void refresh()}><RefreshCw size={17}/></button>
          </div>
          {error && <p className="notice table-notice" role="alert">{error}</p>}
          {loading ? <p className="empty">Loading payments…</p> : visible.length ? <div className="table-overflow">
            <table>
              <thead><tr><th>Order reference</th><th>Amount</th><th>Status</th><th>Created</th><th aria-label="Details"/></tr></thead>
              <tbody>{visible.map(item => <tr key={item.id} className={selected === item.id ? 'selected' : ''}
                onClick={() => { setDetailError(''); setSelected(item.id); }}>
                <td><button className="row-button" type="button" onClick={() => setSelected(item.id)}>{item.orderReference}</button>
                  <span className="row-id">{item.id.slice(0, 8)}</span></td>
                <td className="numeric">{money(item.amountPaise)}</td>
                <td><Badge status={item.status}/></td>
                <td className="date-cell"><time dateTime={item.createdAt}>{formatDate(item.createdAt)}</time></td>
                <td><ChevronRight size={15}/></td>
              </tr>)}</tbody>
            </table>
          </div> : !error && <div className="empty"><CreditCard size={28}/><strong>{items.length ? 'No matching payments' : 'No payments yet'}</strong>
            <span>{items.length ? 'Adjust your search or status filter.' : 'Create a sandbox payment to get started.'}</span></div>}
          <div className="table-footer">{visible.length} of {items.length} recent payments</div>
        </section>
        {selected && selectedDetails && !detailError && <PaymentPanel key={selected} details={selectedDetails} notifications={notifications} close={() => setSelected(undefined)}
          onRefresh={refreshDetail} onAction={next => { setOperationError(''); setOperation(next); }}/>}
        {selected && (detailError || !selectedDetails) && <aside className="panel placeholder">
          <p role={detailError ? 'alert' : 'status'}>{detailError || (detailLoading ? 'Loading payment…' : 'Opening payment…')}</p>
          <button className="secondary" onClick={() => setSelected(undefined)}>Close</button>
        </aside>}
      </div>
    </main>
    {creating && <CreatePayment onClose={() => setCreating(false)}
      onCreated={id => { changeView('Payments'); setCreating(false); setSelected(id); void refresh(); }}/>}
    {operation && selectedDetails && <Dialog title={operationLabels[operation] + ' payment'} onClose={() => setOperation(undefined)} locked={busy}>
      <p className="confirm-copy">{operationLabels[operation]} {money(selectedDetails.payment.amountPaise)} for order <strong>{selectedDetails.payment.orderReference}</strong>?</p>
      {operationError && <p className="notice" role="alert">{operationError}</p>}
      <div className="dialog-actions"><button className="secondary" disabled={busy} onClick={() => setOperation(undefined)}>Go back</button>
        <button className="primary" disabled={busy} onClick={() => void confirm()}>{busy ? 'Submitting…' : operationLabels[operation] + ' payment'}</button></div>
    </Dialog>}
  </div>;
}

function App() {
  const [account, setAccount] = useState<'checking' | 'signed-in' | 'signed-out' | 'failed'>('checking');
  useEffect(() => {
    sessionReady.then(ready => setAccount(ready ? 'signed-in' : 'signed-out')).catch(() => setAccount('failed'));
  }, []);
  if (account === 'signed-in') return <Dashboard/>;
  return <main className="login">
    <section className="login-card">
      <Brand/>
      <h1>Merchant sign-in</h1>
      <p>Manage sandbox payments, settlements and ledger entries.</p>
      {account === 'checking' ? <p role="status">Connecting to Keycloak…</p> :
        account === 'failed' ? <div className="notice" role="alert"><CircleHelp size={17}/> Sign-in is unavailable. Check Keycloak and reload.</div> :
        <button className="primary" onClick={() => void signIn().catch(() => setAccount('failed'))}>Sign in</button>}
      <span className="sandbox"><span/> Sandbox</span>
    </section>
  </main>;
}

createRoot(document.getElementById('root')!).render(<App/>);