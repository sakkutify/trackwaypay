import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ArrowUpRight, Link2, MessageCircle, RefreshCw } from 'lucide-react';
import { ApiError, merchantRequest } from './api';
import { SettlementReports } from './settlement-reports';
import './demo-orders.css';

type State = 'LINK_PENDING' | 'AWAITING_PAYMENT' | 'FAILED' | 'PAID' | 'EXPIRED' | 'CANCELLED'
  | 'REFUND_PENDING' | 'REFUNDED' | 'REFUND_FAILED' | 'REFUND_UNAVAILABLE' | 'SIMULATED_REFUND';
type Gateway = 'RAZORPAY' | 'CASHFREE';
const gatewayName: Record<Gateway, string> = { RAZORPAY: 'Razorpay', CASHFREE: 'Cashfree' };
type Order = {
  id: string;
  orderReference: string;
  amountPaise: number;
  state: State;
  gateway: Gateway;
  checkoutUrl: string | null;
  createdAt: string;
  paidAt: string | null;
  refundedAt: string | null;
  simulatedSettlementAt: string | null;
};
type Workspace = {
  enabled: boolean; mode: 'TEST' | 'LIVE'; razorpayEnabled: boolean; cashfreeEnabled: boolean; orders: Order[];
};
type Details = {
  order: Order;
  timeline: { eventType: string; occurredAt: string }[];
  ledger: { journalKind: string; debitAccount: string; creditAccount: string; amountPaise: number }[];
  receiptNumber: string | null;
  refunds: Refund[];
  refundablePaise: number;
  providerPaymentId: string | null;
  whatsappShareUrl: string | null;
};

type Refund = {
  id: string; requestKey: string; amountPaise: number;
  state: 'SUBMITTING' | 'PENDING' | 'PROCESSED' | 'FAILED' | 'REJECTED' | 'SIMULATED';
  providerId: string | null;
};
const refundLabels: Record<Refund['state'], string> = {
  SUBMITTING: 'Awaiting confirmation', PENDING: 'Pending at gateway', PROCESSED: 'Confirmed',
  FAILED: 'Failed', REJECTED: 'Declined by Razorpay', SIMULATED: 'Simulated',
};
const endpoint = '/api/demo-orders';
const labels: Record<State, string> = {
  LINK_PENDING: 'Link pending', AWAITING_PAYMENT: 'Awaiting payment', FAILED: 'Last attempt failed',
  PAID: 'Paid', EXPIRED: 'Expired', CANCELLED: 'Cancelled',
  REFUND_PENDING: 'Refund pending', REFUNDED: 'Refunded', REFUND_FAILED: 'Refund failed',
  REFUND_UNAVAILABLE: 'Razorpay declined refund', SIMULATED_REFUND: 'Refund simulated',
};
const detailsLabels: Record<string, string> = {
  ...labels, ORDER_CREATED: 'Order created', LINK_CREATED: 'Payment link created',
  PAYMENT: 'Payment', REFUND: 'Refund', SIMULATED_SETTLEMENT: 'Simulated settlement',
  PARTIAL_REFUND: 'Custom refund', SIMULATED_PARTIAL_REFUND: 'Simulated custom refund',
  PARTIAL_REFUND_REQUESTED: 'Custom refund requested', PARTIAL_REFUND_PROCESSED: 'Custom refund confirmed',
  PARTIAL_REFUND_SIMULATED: 'Custom refund simulated',
};
const money = (paise: number) => new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' }).format(paise / 100);
const date = (time: string) => new Intl.DateTimeFormat('en-IN', {
  dateStyle: 'medium', timeStyle: 'short',
}).format(new Date(time));
const errorText = (error: unknown) => {
  if (error instanceof ApiError) {
    if (error.status === 502) return 'The payment gateway did not confirm the request. Retry using this order.';
    if (error.status === 403) return 'The merchant or recipient is not authorized in this environment.';
    if (error.status === 409) return 'This order already has different details or its current status does not allow this action.';
  }
  return error instanceof Error ? error.message : 'The order could not be loaded.';
};

export function DemoOrders() {
  const [workspace, setWorkspace] = useState<Workspace>();
  const [details, setDetails] = useState<Details>();
  const [selected, setSelected] = useState('');
  const [reference, setReference] = useState('');
  const [amount, setAmount] = useState('');
  const [preferredGateway, setPreferredGateway] = useState<Gateway>('RAZORPAY');
  const [mobile, setMobile] = useState('');
  const [customerName, setCustomerName] = useState('');
  const [consent, setConsent] = useState(false);
  const [share, setShare] = useState<{ orderId: string; url: string }>();
  const [loadError, setLoadError] = useState('');
  const [actionError, setActionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirmRefund, setConfirmRefund] = useState(false);
  const [refundAmount, setRefundAmount] = useState('');
  const refundRequest = useRef<{ orderId: string; amountPaise: number; key: string } | undefined>(undefined);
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

  async function run(request: () => Promise<Details>, onSuccess?: (result: Details) => void) {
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
      onSuccess?.(result);
    } catch (failure) {
      setActionError(errorText(failure));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  const selectedGateway = workspace?.cashfreeEnabled && (preferredGateway === 'CASHFREE' || !workspace.razorpayEnabled)
    ? 'CASHFREE' : 'RAZORPAY';

  function create(event: FormEvent) {
    event.preventDefault();
    const value = /^(\d{1,6})(?:\.(\d{1,2}))?$/.exec(amount.trim());
    const amountPaise = value && Number(value[1]) * 100 + Number((value[2] || '').padEnd(2, '0'));
    if (!amountPaise || amountPaise < 100 || amountPaise > 10_000_000 || !reference.trim()) {
      setActionError('Enter an order reference and an amount from ₹1 to ₹1,00,000.');
      return;
    }
    const notifyCustomer = mobile.trim() !== '';
    if (notifyCustomer && (!consent || !/^\+[1-9]\d{6,14}$/.test(mobile.trim()))) {
      setActionError('Enter an international mobile number and confirm WhatsApp consent.');
      return;
    }
    const input = JSON.stringify({
      orderReference: reference.trim(), amountPaise, gateway: selectedGateway,
      whatsapp: notifyCustomer ? { mobile: mobile.trim(), customerName: customerName.trim(), consent } : undefined,
    });
    if (creation.current?.input !== input) creation.current = { input, key: crypto.randomUUID() };
    const { key } = creation.current;
    void run(() => merchantRequest<Details>(endpoint, {
      method: 'POST', headers: { 'Idempotency-Key': key }, body: input,
    }), result => {
      setShare(result.whatsappShareUrl ? { orderId: result.order.id, url: result.whatsappShareUrl } : undefined);
      creation.current = undefined;
      setReference('');
      setAmount('');
      setMobile('');
      setCustomerName('');
      setConsent(false);
    });
  }

  function action(operation: 'sync' | 'refund' | 'simulate-settlement' | 'simulate-refund') {
    const id = selected;
    if (id) void run(() => merchantRequest<Details>(endpoint + '/' + id + '/' + operation, { method: 'POST' }),
      () => setConfirmRefund(false));
  }

  function submitPartial(amountPaise: number, key: string) {
    void run(() => merchantRequest<Details>(endpoint + '/' + selected + '/refunds', {
      method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ amountPaise }),
    }), () => {
      if (refundRequest.current?.key === key) refundRequest.current = undefined;
      setRefundAmount('');
    });
  }

  function createPartial(event: FormEvent) {
    event.preventDefault();
    const value = /^(\d{1,6})(?:\.(\d{1,2}))?$/.exec(refundAmount.trim());
    const amountPaise = value && Number(value[1]) * 100 + Number((value[2] || '').padEnd(2, '0'));
    if (!amountPaise || !current || amountPaise > current.refundablePaise) {
      setActionError('Enter a refund amount within the available balance.');
      return;
    }
    const previous = refundRequest.current;
    const request = previous && previous.orderId === selected && previous.amountPaise === amountPaise
      ? previous
      : { orderId: selected, amountPaise, key: crypto.randomUUID() };
    refundRequest.current = request;
    submitPartial(request.amountPaise, request.key);
  }

  function simulatePartial(id: string) {
    void run(() => merchantRequest<Details>(endpoint + '/' + selected + '/refunds/' + id + '/simulate', { method: 'POST' }));
  }

  const testMode = workspace?.mode !== 'LIVE';
  const modeLabel = testMode ? 'Test Mode' : 'Live Mode';
  const current = details?.order.id === selected ? details : undefined;
  const order = current?.order;
  const canSync = order && (['LINK_PENDING', 'AWAITING_PAYMENT', 'FAILED', 'REFUND_PENDING'].includes(order.state) || current?.refunds.some(refund => refund.state === 'PENDING'));

  return <div className="demo-orders">
    {loadError && <p className="notice" role="alert">{loadError}</p>}
    {actionError && <p className="notice" role="alert">{actionError}</p>}
    {!workspace && !loadError && <p role="status">Loading payment links…</p>}
    {workspace && !workspace.enabled && <p className="notice" role="status">
      Payments are temporarily unavailable in {modeLabel}. Previously created orders are still visible.
    </p>}
    {workspace?.enabled && <form className="list demo-order-form" onSubmit={create}>
      <div>
        <div className="demo-order-title">
          <h2>Create a payment link</h2><span className="sandbox">{modeLabel}</span>
        </div>
        <p className="workspace-caption">{testMode ? 'Test links use sample payments.' : 'Live links accept real payments.'}</p>
        <label>Payment gateway<select className="reconciliation-input" value={selectedGateway} disabled={busy}
          onChange={event => setPreferredGateway(event.target.value as Gateway)}>
          {workspace.razorpayEnabled && <option value="RAZORPAY">Razorpay</option>}
          {workspace.cashfreeEnabled && <option value="CASHFREE">Cashfree Sandbox</option>}
        </select></label>
      </div>
      <label>Order reference<input value={reference} onChange={event => setReference(event.target.value)}
        required maxLength={100} placeholder="ORD-1024" disabled={busy}/></label>
      <label>Amount in INR<input value={amount} onChange={event => setAmount(event.target.value)}
        required inputMode="decimal" maxLength={9} placeholder="1499.00" disabled={busy}/></label>
      <button className="primary" type="submit" disabled={busy}><Link2 size={17} aria-hidden="true"/> Create link</button>
      <fieldset className="demo-whatsapp-form" disabled={busy}>
        <legend>Share via WhatsApp</legend>
        <div className="demo-whatsapp-fields">
          <label>Customer mobile (optional)<input type="tel" value={mobile} placeholder="+919876543210"
            maxLength={16} onChange={event => { setMobile(event.target.value); setConsent(false); }}/></label>
          <label>Customer name (optional)<input value={customerName} maxLength={80}
            onChange={event => setCustomerName(event.target.value)}/></label>
        </div>
        {mobile.trim() && <label className="demo-whatsapp-check">
          <input type="checkbox" required checked={consent} onChange={event => setConsent(event.target.checked)}/>
          {testMode ? 'The recipient knows this is a test and agreed to receive the link.'
            : 'The customer agreed to receive this payment link on WhatsApp.'}
        </label>}
      </fieldset>
    </form>}
    {workspace && <div className="demo-order-grid">
      <section className="list" aria-label="Payment link orders">
        <div className="list-heading"><h2>Recent payment link orders</h2></div>
        {workspace.orders.length ? <div className="table-overflow"><table>
          <thead><tr><th>Order</th><th>Gateway</th><th>Amount</th><th>Payment status</th></tr></thead>
          <tbody>{workspace.orders.map(item => <tr key={item.id} className={selected === item.id ? 'selected' : ''}>
            <td><button type="button" className="row-button" aria-pressed={selected === item.id} disabled={busy}
              onClick={() => { setSelected(item.id); setActionError(''); setConfirmRefund(false); setRefundAmount(''); }}>{item.orderReference}</button></td>
            <td>{gatewayName[item.gateway]}</td><td className="numeric">{money(item.amountPaise)}</td><td>{labels[item.state]}</td>
          </tr>)}</tbody>
        </table></div> : <p className="empty">No payment links yet.</p>}
      </section>
      {selected && <section className="list demo-order-details" aria-label="Order details">
        {!order ? <p role="status">Loading order…</p> : <>
          <div className="demo-order-title"><h2>{order.orderReference}</h2><span className="sandbox">{gatewayName[order.gateway]} · {modeLabel}</span></div>
          <p className="demo-order-amount">{money(order.amountPaise)}</p>
          <p role="status">{labels[order.state]}{order.simulatedSettlementAt && ' · Settlement simulated'}</p>
          {order.checkoutUrl && workspace.enabled && <div className="demo-order-actions">
            <a className="primary" href={order.checkoutUrl} target="_blank" rel="noopener noreferrer">
              {testMode ? 'Open test checkout' : 'Open checkout'} <ArrowUpRight size={16} aria-hidden="true"/>
            </a>
            {share?.orderId === order.id && <a className="secondary" href={share.url}
              target="_blank" rel="noopener noreferrer">
              <MessageCircle size={16} aria-hidden="true"/> Open WhatsApp
            </a>}

          </div>}
          {workspace.enabled && <div className="demo-order-actions">
            {canSync && <button className="secondary" type="button" disabled={busy} onClick={() => action('sync')}>
              <RefreshCw size={16} aria-hidden="true"/> Refresh provider status
            </button>}
            {testMode && order.state === 'PAID' && !order.simulatedSettlementAt && current.refundablePaise === order.amountPaise && <button className="secondary" type="button"
              disabled={busy} onClick={() => action('simulate-settlement')}>Simulate settlement</button>}
            {((order.state === 'PAID' && current.refundablePaise === order.amountPaise) || order.state === 'REFUND_PENDING') && <button className="secondary" type="button"
              disabled={busy} onClick={() => setConfirmRefund(true)}>{testMode ? 'Request test refund' : 'Request refund'}</button>}
          </div>}
          {workspace.enabled && current.refundablePaise > 0 && <form className="demo-order-receipt" onSubmit={createPartial}>
            <h3>Refund a custom amount</h3>
            <p>Available to refund {money(current.refundablePaise)}</p>
            <label>Refund amount in INR<input className="reconciliation-input" value={refundAmount} inputMode="decimal"
              required maxLength={9} onChange={event => setRefundAmount(event.target.value)}/></label>
            <div className="demo-order-actions"><button className="secondary" disabled={busy} type="submit">
              {testMode ? 'Request custom test refund' : 'Request custom refund'}
            </button></div>
          </form>}
          {current.refunds.length > 0 && <section className="demo-order-history" aria-label="Refund operations">
            <h3>Refund operations</h3>
            <ul>{current.refunds.map(refund => <li key={refund.id}>
              <strong>{money(refund.amountPaise)} · {refundLabels[refund.state]}</strong>
              {refund.providerId && <span>{refund.providerId}</span>}
              {workspace.enabled && refund.state === 'SUBMITTING' && <button className="secondary" disabled={busy}
                type="button" onClick={() => submitPartial(refund.amountPaise, refund.requestKey)}>Retry confirmation</button>}
              {testMode && refund.state === 'REJECTED' && refund.amountPaise <= current.refundablePaise &&
                <button className="secondary" type="button" disabled={busy}
                  onClick={() => simulatePartial(refund.id)}>Simulate this refund</button>}
            </li>)}</ul>
          </section>}
          {testMode && order.state === 'REFUND_UNAVAILABLE' && <div className="demo-order-receipt">
            <p>Razorpay declined the test refund. You can still simulate a full refund in the demo ledger.</p>
            <button className="secondary" type="button" disabled={busy} onClick={() => action('simulate-refund')}>
              Simulate refund
            </button>
          </div>}
          {confirmRefund && <div className="demo-order-receipt">
            <p>Request a full {testMode ? 'test refund' : 'refund'} of {money(order.amountPaise)}?</p>
            <div className="demo-order-actions">
              <button className="secondary" disabled={busy} onClick={() => setConfirmRefund(false)}>Cancel</button>
              <button className="primary" disabled={busy} onClick={() => action('refund')}>{testMode ? 'Confirm test refund' : 'Confirm refund'}</button>
            </div>
          </div>}
          {current.receiptNumber && order.paidAt && <section className="demo-order-receipt" aria-label="Payment receipt">
            <h3>{testMode ? 'Test receipt' : 'Receipt'}</h3><p>{current.receiptNumber} · {money(order.amountPaise)}</p>
            <p>Paid {date(order.paidAt)}</p>{current.providerPaymentId && <p>Gateway reference {current.providerPaymentId}</p>}
            {order.refundedAt && <p>Refunded {date(order.refundedAt)}</p>}
            {order.state === 'SIMULATED_REFUND' && <p>Refund simulated in TrackwayPay.</p>}
          </section>}
          <section className="demo-order-history" aria-label="Payment timeline">
            <h3>Payment timeline</h3>
            <ol>{current.timeline.map((item, index) => <li key={item.eventType + index}>
              <span>{detailsLabels[item.eventType] || item.eventType}</span><time>{date(item.occurredAt)}</time>
            </li>)}</ol>
          </section>
          {current.ledger.length > 0 && <section className="demo-order-history" aria-label="Payment ledger">
            <h3>{testMode ? 'Demo ledger' : 'Payment ledger'}</h3>
            <ul>{current.ledger.map((journal, index) => <li key={journal.journalKind + index}>
              <strong>{journal.journalKind === 'REFUND' && order.state === 'SIMULATED_REFUND'
                ? 'Simulated refund' : detailsLabels[journal.journalKind]} · {money(journal.amountPaise)}</strong>
              <span>Debit {journal.debitAccount} · Credit {journal.creditAccount}</span>
            </li>)}</ul>
          </section>}
        </>}
      </section>}
    </div>}
    {workspace && <SettlementReports testMode={testMode}/>}
  </div>;
}
