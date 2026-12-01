import { useState } from 'react';
import type { FormEvent } from 'react';
import { merchantRequest } from './api';

type Source = 'RAZORPAY' | 'CASHFREE' | 'SIMULATOR';
type Status = 'MATCHED' | 'AMOUNT_MISMATCH' | 'AWAITING_SETTLEMENT' | 'MISSING_IN_REPORT' | 'MISSING_IN_LEDGER';
type Finding = {
  kind: 'PAYMENT' | 'REFUND'; reference: string; ledgerPaise: number | null; reportPaise: number | null; status: Status;
};

const statuses: Record<Status, string> = {
  MATCHED: 'Matched', AMOUNT_MISMATCH: 'Amount mismatch', AWAITING_SETTLEMENT: 'Awaiting settlement',
  MISSING_IN_REPORT: 'Missing from report', MISSING_IN_LEDGER: 'Missing from ledger',
};
const money = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });
const amount = (paise: number | null) => paise === null ? '—' : money.format(paise / 100);
const utcDate = (days: number) => new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10);

function parseReport(csv: string) {
  const lines = csv.trim().split(/\r?\n/);
  if (lines.shift()?.trim() !== 'kind,reference,amount_paise') {
    throw new Error('Start the report with kind,reference,amount_paise.');
  }
  if (lines.length > 1000) throw new Error('Use at most 1,000 report rows.');
  return lines.map((line, index) => {
    const fields = line.split(',').map(field => field.trim());
    const [kind, reference, value] = fields;
    if (fields.length !== 3 || !['PAYMENT', 'REFUND'].includes(kind) ||
        !/^[A-Za-z0-9_-]{1,80}$/.test(reference) || !/^\d+$/.test(value) ||
        Number(value) < 1 || !Number.isSafeInteger(Number(value))) {
      throw new Error('Check the kind, reference and amount on row ' + (index + 2) + '.');
    }
    return { kind, reference, amountPaise: Number(value) };
  });
}

export function SettlementReports({ testMode }: { testMode: boolean }) {
  const [source, setSource] = useState<Source>('RAZORPAY');
  const [from, setFrom] = useState(() => utcDate(-7));
  const [until, setUntil] = useState(() => utcDate(1));
  const [csv, setCsv] = useState('');
  const [rows, setRows] = useState<Finding[]>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function compare(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    setRows(undefined);
    setError('');
    try {
      const lines = parseReport(csv);
      setBusy(true);
      setRows(await merchantRequest<Finding[]>('/api/demo-orders/reconciliation', {
        method: 'POST', body: JSON.stringify({ source, from, until, lines }),
      }));
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'Unable to compare the report.');
    } finally {
      setBusy(false);
    }
  }

  return <section className="list reconciliation-panel" aria-label="Settlement reconciliation">
    <h2>Settlement reconciliation</h2>
    <p className="workspace-caption">Compare a gateway report with posted ledger amounts.</p>
    <form onSubmit={compare}>
      <fieldset className="reconciliation-fields" disabled={busy}>
        <label>Gateway<select className="reconciliation-input" value={source}
          onChange={event => { setSource(event.target.value as Source); setRows(undefined); }}>
          <option value="RAZORPAY">Razorpay</option>
          {testMode && <option value="CASHFREE">Cashfree Sandbox</option>}
          {testMode && <option value="SIMULATOR">TrackwayPay simulator</option>}
        </select></label>
        <label>From (UTC)<input className="reconciliation-input" type="date" required value={from}
          onChange={event => { setFrom(event.target.value); setRows(undefined); }}/></label>
        <label>Until (exclusive, UTC)<input className="reconciliation-input" type="date" required value={until}
          onChange={event => { setUntil(event.target.value); setRows(undefined); }}/></label>
        <label className="reconciliation-csv">Report CSV<textarea className="reconciliation-input" rows={4} required
          maxLength={120000} placeholder={'kind,reference,amount_paise\nPAYMENT,pay_example,100000'}
          value={csv} onChange={event => { setCsv(event.target.value); setRows(undefined); }}/></label>
        <button className="secondary" type="submit">{busy ? 'Comparing…' : 'Compare report'}</button>
      </fieldset>
    </form>
    {error && <p role="alert" className="notice">{error}</p>}
    {rows && (rows.length ? <div className="table-overflow"><table>
      <thead><tr><th>Reference</th><th>Kind</th><th>Ledger</th><th>Report</th><th>Result</th></tr></thead>
      <tbody>{rows.map(row => <tr key={row.kind + ':' + row.reference}>
        <td>{row.reference}</td><td>{row.kind === 'PAYMENT' ? 'Payment' : 'Refund'}</td>
        <td>{amount(row.ledgerPaise)}</td><td>{amount(row.reportPaise)}</td><td>{statuses[row.status]}</td>
      </tr>)}</tbody>
    </table></div> : <p role="status">No report or ledger entries for this window.</p>)}
  </section>;
}
