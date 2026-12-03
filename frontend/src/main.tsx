import { createRoot } from 'react-dom/client';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import {
  Activity, BookOpen, Check, ChevronRight, CircleHelp, CreditCard, Landmark, Link2, LogOut,
  Plus, RefreshCw, Search, Webhook, X,
} from 'lucide-react';

import {
  ApiError, authorize, getPayment, initializeSession, listNotifications, listPayments, replayNotification,
  session, signIn, signOut, registerDemo, statuses, streamPayments, updatePayment,
} from './api';
import type { Notification, Operation, Outcome, PaymentDetails, PaymentInput, PaymentSummary, Status } from './api';
import { Brand } from './brand';
import { Landing } from './landing';
import { DashboardOverview } from './dashboard-overview';
import { DemoOrders } from './demo-orders';
import { PageScene } from './page-scene';
import './styles.css';
import './dashboard.css';

type View = 'Payment Links' | 'Payments' | 'Settlements' | 'Ledger';
const navigation = [
  { title: 'Payment Links', icon: Link2 },
  { title: 'Payments', icon: CreditCard },
  { title: 'Settlements', icon: Landmark },
  { title: 'Ledger', icon: BookOpen },
] as const;
const detailTabs = [
  { name: 'Activity', icon: Activity },
  { name: 'Ledger', icon: BookOpen },
  { name: 'Webhooks', icon: Webhook },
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

function Badge({ status }: { status: Status }) {
  return <span className={'badge ' + status.toLowerCase()}>{labels[status]}</span>;
}

function Dialog({ title, children, onClose, locked = false }: {
  title: string; children: ReactNode; onClose: () => void; locked?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const titleId = useId();
  useEffect(() => { dialog.current?.showModal(); }, []);
  return <dialog ref={dialog} aria-labelledby={titleId} onCancel={event => { event.preventDefault(); if (!locked) onClose(); }}>
    <div className="dialog-header">
      <h2 id={titleId}>{title}</h2>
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
  const [tab, setTab] = useState<(typeof detailTabs)[number]['name']>('Activity');
  const tabId = useId();
  const tabButtons = useRef<(HTMLButtonElement | null)[]>([]);
  const panel = useRef<HTMLElement>(null);

  useEffect(() => {
    if (window.matchMedia('(max-width: 850px)').matches) {
      panel.current?.scrollIntoView({ block: 'start' });
    }
  }, []);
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
  return <aside ref={panel} className="panel" aria-label="Payment details">
    <div className="panel-top"><span>Payment details</span><button className="icon-button" aria-label="Close payment details" onClick={close}><X size={18}/></button></div>
    <div className="panel-inner">
      <div className="payment-overview">
        <div className="payment-reference">{payment.orderReference}</div>
        <div className="amount-row"><strong>{money(payment.amountPaise)}</strong><Badge status={payment.status}/></div>
        <div className="payment-id" title={payment.id}>{payment.id}</div>
      </div>
      {(payment.status === 'AUTHORIZED' || payment.status === 'SETTLED' || payment.status === 'CAPTURED') &&
        <div className="payment-actions">
          {payment.status === 'AUTHORIZED' ? <>
            <button className="primary compact" onClick={() => onAction('capture')}>Capture</button>
            <button className="secondary compact" onClick={() => onAction('cancel')}>Cancel authorization</button>
          </> : <button className="secondary compact" onClick={() => onAction('refund')}>Issue refund</button>}
        </div>}
      <div className="detail-tabs" role="tablist" aria-label="Payment detail sections">
        {detailTabs.map(({ name, icon: Icon }, index) => <button key={name} ref={element => { tabButtons.current[index] = element; }}
          className="detail-tab" id={tabId + '-' + name} type="button" role="tab"
          aria-selected={tab === name} aria-controls={tabId + '-content-' + name} tabIndex={tab === name ? 0 : -1}
          onClick={() => setTab(name)}
          onKeyDown={event => {
            const positions: Record<string, number> = {
              ArrowLeft: (index + detailTabs.length - 1) % detailTabs.length,
              ArrowRight: (index + 1) % detailTabs.length, Home: 0, End: detailTabs.length - 1,
            };
            const next = positions[event.key];
            if (next === undefined) return;
            event.preventDefault();
            setTab(detailTabs[next].name);
            tabButtons.current[next]?.focus();
          }}><Icon aria-hidden="true" size={16}/>{name}</button>)}
      </div>
      <section className="panel-section" id={tabId + '-content-Activity'} role="tabpanel"
        aria-labelledby={tabId + '-Activity'} hidden={tab !== 'Activity'} tabIndex={0}>
        <ol className="timeline">
          {timeline.map(event => <li key={event.status}><span className="timeline-mark"><Check size={13}/></span>
            <strong>{labels[event.status]}</strong><time dateTime={event.at}>{formatDate(event.at)}</time></li>)}
        </ol>
      </section>
      <section className="panel-section" id={tabId + '-content-Ledger'} role="tabpanel"
        aria-labelledby={tabId + '-Ledger'} hidden={tab !== 'Ledger'} tabIndex={0}>
        {ledger.length ? <div className="ledger-entries">
          {ledger.map(entry => <div className="posting" key={entry.journalKind + entry.side}>
            <span><strong>{readable(entry.account)}</strong><small>{readable(entry.journalKind)} · {readable(entry.side)}</small></span>
            <span>{money(entry.amountPaise)}</span>
          </div>)}
        </div> : <p className="muted">Entries appear after capture.</p>}
      </section>
      <section className="panel-section" id={tabId + '-content-Webhooks'} role="tabpanel"
        aria-labelledby={tabId + '-Webhooks'} hidden={tab !== 'Webhooks'} tabIndex={0}>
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
  const [view, setView] = useState<View>('Payment Links');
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

  function changeView(next: View) {
    setView(next);
    setStatus('');
    setSearch('');
    setSelected(undefined);
  }

  const accountName = session.tokenParsed?.name;
  const merchantName = (typeof accountName === 'string' && accountName.trim()) || 'Demo merchant';
  const initials = merchantName.split(/\s+/).slice(0, 2).map(word => word[0]).join('').toUpperCase();

  return <div className="workspace">
    <header className="workspace-topbar">
      <div className="workspace-topbar-inner">
        <Brand/>
        <div className="workspace-account">
          <div className="workspace-merchant"><span className="avatar" aria-hidden="true">{initials}</span>
            <strong title={merchantName}>{merchantName}</strong>
          </div>
          <button type="button" className="signout" onClick={() => void signOut()}><LogOut size={17} aria-hidden="true"/>Sign out</button>
        </div>
      </div>
    </header>
    <main>
      <header className="page-header">
        <div>
          <div className="heading-group"><h1>{view}</h1>{view !== 'Payment Links' && <span className="sandbox"><span/> Sandbox</span>}</div>
          <p className="workspace-caption">{view === 'Payment Links' ? 'Create Razorpay payment links and share them with customers.' : view === 'Payments' ? 'Track payments from authorization to settlement.'
            : view === 'Settlements' ? 'See which captured payments are pending or settled.'
              : 'Explore the ledger entries posted for each payment.'}</p>
        </div>
        {view !== 'Payment Links' && <button className="primary create-payment" onClick={() => setCreating(true)}><Plus size={18}/> Create payment</button>}
      </header>
      <nav className="workspace-nav" aria-label="Merchant workspace">
        {navigation.map(({ title, icon: Icon }) =>
          <button type="button" key={title} className={title === view ? 'nav-active' : ''} aria-current={title === view ? 'page' : undefined}
            onClick={() => changeView(title)}><Icon size={18} aria-hidden="true"/>{title}</button>)}
      </nav>
      {view === 'Payment Links' ? <DemoOrders/> : <>
      {view === 'Payments' && <DashboardOverview items={items} loading={loading} unavailable={loading || (!!error && !items.length)} money={money}/>}
      <div className={'content' + (selected ? ' has-panel' : '')}>
        <section className="list" aria-label={view + ' list'}>
          <div className="list-heading"><h2>Recent {view === 'Payments' ? 'payments' : view === 'Settlements' ? 'settlements' : 'ledger activity'}</h2></div>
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
      </>}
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

function MerchantArea() {
  const [signup, setSignup] = useState({ google: false, keycloak: false });
  const [account, setAccount] = useState<'checking' | 'signed-in' | 'signed-out' | 'failed'>('checking');
  useEffect(() => {
    document.title = 'TrackwayPay | Merchant dashboard';
    const controller = new AbortController();
    void fetch('/api/demo-config', { signal: controller.signal })
      .then(response => response.ok ? response.json() : null)
      .then(config => setSignup({
        google: config?.googleSignupEnabled === true,
        keycloak: config?.signupEnabled === true,
      }))
      .catch(() => { /* Existing merchant sign-in works independently of signup. */ });
    initializeSession().then(ready => setAccount(ready ? 'signed-in' : 'signed-out')).catch(() => setAccount('failed'));
    return () => controller.abort();
  }, []);
  if (account === 'signed-in') return <Dashboard/>;
  return <main className="login">
    <section className="login-card" aria-labelledby="merchant-title">
      <Brand/>
      <h1 id="merchant-title">Merchant sign-in</h1>
      <p>Manage sandbox payments, settlements and ledger entries.</p>
      {account === 'checking' ? <p role="status">Connecting to Keycloak…</p> :
        account === 'failed' ? <div className="notice" role="alert"><CircleHelp size={17}/> Sign-in is unavailable. Check Keycloak and reload.</div> :
        <div className="login-actions">
          <button className="primary" onClick={() => void signIn().catch(() => setAccount('failed'))}>Sign in</button>
          {signup.google && <button className="primary" aria-label="Create account with Google" onClick={() => void signIn('google').catch(() => setAccount('failed'))}>
            Create account
          </button>}
          {signup.keycloak && <button className="primary" onClick={() => void registerDemo().catch(() => setAccount('failed'))}>
            Create demo account
          </button>}
        </div>}
    </section>
  </main>;
}

function App() {
  const merchant = window.location.pathname.replace(/\/$/, '') === '/dashboard';
  return <div className="site-shell" data-scene={merchant ? 'merchant' : 'landing'}>
    <PageScene/>
    {merchant ? <MerchantArea/> : <Landing/>}
  </div>;
}

createRoot(document.getElementById('root')!).render(<App/>);
