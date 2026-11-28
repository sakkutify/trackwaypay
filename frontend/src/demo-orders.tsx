import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ArrowUpRight, Link2, RefreshCw, Share2 } from 'lucide-react';
import { ApiError, merchantRequest } from './api';
import './demo-orders.css';

type State = 'LINK_PENDING' | 'AWAITING_PAYMENT' | 'FAILED' | 'PAID' | 'EXPIRED' | 'CANCELLED'
  | 'REFUND_PENDING' | 'REFUNDED' | 'REFUND_FAILED' | 'REFUND_UNAVAILABLE' | 'SIMULATED_REFUND';
type Order = {
  id: string;
  orderReference: string;
  amountPaise: number;
  state: State;
  checkoutUrl: string | null;
  createdAt: string;
  paidAt: string | null;
  refundedAt: string | null;
  simulatedSettlementAt: string | null;
};
type Workspace = { enabled: boolean; orders: Order[] };
type Details = {
  order: Order;
  timeline: { eventType: string; occurredAt: string }[];
  ledger: { journalKind: string; debitAccount: string; creditAccount: string; amountPaise: number }[];
  receiptNumber: string | null;
};

const endpoint = '/api/demo-orders';
const labels: Record<State, string> = {
  LINK_PENDING: 'Link pending', AWAITING_PAYMENT: 'Awaiting payment', FAILED: 'Last attempt failed',
  PAID: 'Paid', EXPIRED: 'Expired', CANCELLED: 'Cancelled',
  REFUND_PENDING: 'Refund pending', REFUNDED: 'Refunded', REFUND_FAILED: 'Refund failed',
  REFUND_UNAVAILABLE: 'Razorpay declined test refund', SIMULATED_REFUND: 'Refund simulated',
};
const detailsLabels: Record<string, string> = {
  ...labels, ORDER_CREATED: 'Order created', LINK_CREATED: 'Razorpay test link created',
  PAYMENT: 'Test payment', REFUND: 'Test refund', SIMULATED_SETTLEMENT: 'Simulated settlement',
};
const money = (paise: number) => new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' }).format(paise / 100);
const date = (time: string) => new Intl.DateTimeFormat('en-IN', {
  dateStyle: 'medium', timeStyle: 'short',
}).format(new Date(time));
const errorText = (error: unknown) => error instanceof ApiError && error.status === 502
  ? 'Razorpay Test Mode did not confirm the request. Retry using this order.'
  : error instanceof Error ? error.message : 'The order could not be loaded.';

export function DemoOrders() {
  const [workspace, setWorkspace] = useState<Workspace>();
  const [details, setDetails] = useState<Details>();
  const [selected, setSelected] = useState('');
  const [reference, setReference] = useState('');
  const [amount, setAmount] = useState('');
  const [loadError, setLoadError] = useState('');
  const [actionError, setActionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirmRefund, setConfirmRefund] = useState(false);
  const creation = useRef<{ input: string; key: string } | undefined>(undefined);
  const inFlight = useRef(false);

  useEffect(() => {
    if (busy) return;
    const controller = new AbortController();
    let polling = false;
    const read = async () => {
      if (polling || inFlight.current) return;
      polling = true;
      try {
        const [list, item] = await Promise.all([
          merchantRequest<Workspace>(endpoint, { signal: controller.signal }),
          selected ? merchantRequest<Details>(endpoint + '/' + selected, { signal: controller.signal }) : undefined,
        ]);
        if (!controller.signal.aborted && !inFlight.current) {
          setWorkspace(list);
          setDetails(item);
          setLoadError('');
        }
      } catch (failure) {
        if (!controller.signal.aborted) setLoadError(errorText(failure));
      } finally {
        polling = false;
      }
    };
    const visibleRead = () => { if (!document.hidden) void read(); };
    void read();
    const timer = window.setInterval(visibleRead, 5000);
    document.addEventListener('visibilitychange', visibleRead);
    return () => {
      controller.abort();
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', visibleRead);
    };
  }, [busy, selected]);

  async function run(request: () => Promise<Details>, onSuccess?: () => void) {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setActionError('');
    try {
      const result = await request();
      setDetails(result);
      setSelected(result.order.id);
      setWorkspace(current => current && {
        ...current, orders: [result.order, ...current.orders.filter(order => order.id !== result.order.id)],
      });
      onSuccess?.();
    } catch (failure) {
      setActionError(errorText(failure));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  function create(event: FormEvent) {
    event.preventDefault();
    const value = /^(\d{1,6})(?:\.(\d{1,2}))?$/.exec(amount.trim());
    const amountPaise = value && Number(value[1]) * 100 + Number((value[2] || '').padEnd(2, '0'));
    if (!amountPaise || amountPaise < 100 || amountPaise > 10_000_000 || !reference.trim()) {
      setActionError('Enter an order reference and an amount from ₹1 to ₹1,00,000.');
      return;
    }
    const input = JSON.stringify({ orderReference: reference.trim(), amountPaise });
    if (creation.current?.input !== input) creation.current = { input, key: crypto.randomUUID() };
    const { key } = creation.current;
    void run(() => merchantRequest<Details>(endpoint, {
      method: 'POST', headers: { 'Idempotency-Key': key }, body: input,
    }), () => {
      creation.current = undefined;
      setReference('');
      setAmount('');
    });
  }

  function action(operation: 'sync' | 'refund' | 'simulate-settlement' | 'simulate-refund') {
    const id = selected;
    if (id) void run(() => merchantRequest<Details>(endpoint + '/' + id + '/' + operation, { method: 'POST' }),
      () => setConfirmRefund(false));
  }

  const current = details?.order.id === selected ? details : undefined;
  const order = current?.order;
  const canSync = order && ['LINK_PENDING', 'AWAITING_PAYMENT', 'FAILED', 'REFUND_PENDING'].includes(order.state);

  return <div className="demo-orders">
    {loadError && <p className="notice" role="alert">{loadError}</p>}
    {actionError && <p className="notice" role="alert">{actionError}</p>}
    {!workspace && !loadError && <p role="status">Loading demo orders…</p>}
    {workspace && !workspace.enabled && <p className="notice" role="status">
      Razorpay Test Mode is temporarily unavailable. Previously created orders are still visible.
    </p>}
    {workspace?.enabled && <form className="list demo-order-form" onSubmit={create}>
      <div>
        <h2>Create a test payment link</h2>
        <p className="workspace-caption">Use sample order details. No real money is collected.</p>
      </div>
      <label>Order reference<input value={reference} onChange={event => setReference(event.target.value)}
        required maxLength={100} placeholder="ORD-1024" disabled={busy}/></label>
      <label>Amount in INR<input value={amount} onChange={event => setAmount(event.target.value)}
        required inputMode="decimal" maxLength={9} placeholder="1499.00" disabled={busy}/></label>
      <button className="primary" type="submit" disabled={busy}><Link2 size={17} aria-hidden="true"/> Create test link</button>
    </form>}
    {workspace && <div className="demo-order-grid">
      <section className="list" aria-label="Demo orders">
        <div className="list-heading"><h2>Recent demo orders</h2></div>
        {workspace.orders.length ? <div className="table-overflow"><table>
          <thead><tr><th>Order</th><th>Amount</th><th>Payment status</th></tr></thead>
          <tbody>{workspace.orders.map(item => <tr key={item.id} className={selected === item.id ? 'selected' : ''}>
            <td><button type="button" className="row-button" aria-pressed={selected === item.id} disabled={busy}
              onClick={() => { setSelected(item.id); setActionError(''); setConfirmRefund(false); }}>{item.orderReference}</button></td>
            <td className="numeric">{money(item.amountPaise)}</td><td>{labels[item.state]}</td>
          </tr>)}</tbody>
        </table></div> : <p className="empty">No demo orders yet.</p>}
      </section>
      {selected && <section className="list demo-order-details" aria-label="Order details">
        {!order ? <p role="status">Loading order…</p> : <>
          <div className="demo-order-title"><h2>{order.orderReference}</h2><span className="sandbox">Test Mode</span></div>
          <p className="demo-order-amount">{money(order.amountPaise)}</p>
          <p role="status">{labels[order.state]}{order.simulatedSettlementAt && ' · Settlement simulated'}</p>
          {order.checkoutUrl && workspace.enabled && <div className="demo-order-actions">
            <a className="primary" href={order.checkoutUrl} target="_blank" rel="noopener noreferrer">
              Open test checkout <ArrowUpRight size={16} aria-hidden="true"/>
            </a>
            <a className="secondary" href={'https://wa.me/?text=' + encodeURIComponent(
              'TrackwayPay Test Mode · Order ' + order.orderReference + ' · ' + money(order.amountPaise)
              + '\nDemo payment only. ' + order.checkoutUrl,
            )} target="_blank" rel="noopener noreferrer"><Share2 size={16} aria-hidden="true"/> Share on WhatsApp</a>
          </div>}
          {workspace.enabled && <div className="demo-order-actions">
            {canSync && <button className="secondary" type="button" disabled={busy} onClick={() => action('sync')}>
              <RefreshCw size={16} aria-hidden="true"/> Refresh provider status
            </button>}
            {order.state === 'PAID' && !order.simulatedSettlementAt && <button className="secondary" type="button"
              disabled={busy} onClick={() => action('simulate-settlement')}>Simulate settlement</button>}
            {(order.state === 'PAID' || order.state === 'REFUND_PENDING') && <button className="secondary" type="button"
              disabled={busy} onClick={() => setConfirmRefund(true)}>Request test refund</button>}
          </div>}
          {order.state === 'REFUND_UNAVAILABLE' && <div className="demo-order-receipt">
            <p>Razorpay declined the test refund. You can still simulate a full refund in the demo ledger.</p>
            <button className="secondary" type="button" disabled={busy} onClick={() => action('simulate-refund')}>
              Simulate refund
            </button>
          </div>}
          {confirmRefund && <div className="demo-order-receipt">
            <p>Request a full test refund of {money(order.amountPaise)}?</p>
            <div className="demo-order-actions">
              <button className="secondary" disabled={busy} onClick={() => setConfirmRefund(false)}>Cancel</button>
              <button className="primary" disabled={busy} onClick={() => action('refund')}>Confirm test refund</button>
            </div>
          </div>}
          {current.receiptNumber && order.paidAt && <section className="demo-order-receipt" aria-label="Test receipt">
            <h3>Test receipt</h3><p>{current.receiptNumber} · {money(order.amountPaise)}</p>
            <p>Paid {date(order.paidAt)}</p>
            {order.refundedAt && <p>Refunded {date(order.refundedAt)}</p>}
            {order.state === 'SIMULATED_REFUND' && <p>Refund simulated in TrackwayPay.</p>}
          </section>}
          <section className="demo-order-history" aria-label="Payment timeline">
            <h3>Payment timeline</h3>
            <ol>{current.timeline.map((item, index) => <li key={item.eventType + index}>
              <span>{detailsLabels[item.eventType] || item.eventType}</span><time>{date(item.occurredAt)}</time>
            </li>)}</ol>
          </section>
          {current.ledger.length > 0 && <section className="demo-order-history" aria-label="Demo ledger">
            <h3>Demo ledger</h3>
            <ul>{current.ledger.map(journal => <li key={journal.journalKind}>
              <strong>{journal.journalKind === 'REFUND' && order.state === 'SIMULATED_REFUND'
                ? 'Simulated refund' : detailsLabels[journal.journalKind]} · {money(journal.amountPaise)}</strong>
              <span>Debit {journal.debitAccount} · Credit {journal.creditAccount}</span>
            </li>)}</ul>
          </section>}
        </>}
      </section>}
    </div>}
  </div>;
}
