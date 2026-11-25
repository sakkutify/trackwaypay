import { useState } from 'react';
import { Activity, Landmark, ReceiptText } from 'lucide-react';
import type { PaymentSummary } from './api';

const shortDate = new Intl.DateTimeFormat('en-IN', { day: 'numeric', month: 'short' });
const fullDate = new Intl.DateTimeFormat('en-IN', { weekday: 'long', day: 'numeric', month: 'long' });

export function DashboardOverview({ items, loading, unavailable, money }: {
  items: PaymentSummary[];
  loading: boolean;
  unavailable: boolean;
  money: (paise: number) => string;
}) {
  const [days, setDays] = useState<7 | 14>(7);
  const today = new Date();
  const counts = new Map<string, number>();
  let settled = 0;
  let pending = 0;

  for (const payment of items) {
    const key = new Date(payment.createdAt).toDateString();
    counts.set(key, (counts.get(key) ?? 0) + 1);
    if (payment.status === 'SETTLED') settled += payment.amountPaise;
    if (payment.status === 'CAPTURED') pending += payment.amountPaise;
  }

  const series = Array.from({ length: days }, (_, index) => {
    const date = new Date(today.getFullYear(), today.getMonth(), today.getDate() - days + 1 + index);
    return { date, count: counts.get(date.toDateString()) ?? 0 };
  });
  const highest = Math.max(1, ...series.map(day => day.count));
  const total = series.reduce((sum, day) => sum + day.count, 0);

  return <section className="dashboard-overview" aria-label="Payment overview">
    <article className="settled-card">
      <div className="settled-card-heading"><span className="settled-card-icon"><Landmark size={22} aria-hidden="true"/></span>
        <h2>Currently settled</h2></div>
      <strong className="settled-total">{unavailable ? '—' : money(settled)}</strong>
      <div className="settled-card-bottom">
        <div><span>Pending settlement</span><strong>{unavailable ? '—' : money(pending)}</strong></div>
        <div><span>Recent payments</span><strong>{unavailable ? '—' : items.length}</strong></div>
      </div>
    </article>

    <article className="activity-card" aria-labelledby="activity-title">
      <div className="activity-header">
        <div className="activity-title">
          <Activity size={19} aria-hidden="true"/>
          <div><h2 id="activity-title">Payment activity</h2>
            <p>{unavailable ? 'Daily payment count' : total + (total === 1 ? ' payment' : ' payments') + ' in the last ' + days + ' days'}</p>
          </div>
        </div>
        <div className="activity-range" role="group" aria-label="Payment activity range">
          <button type="button" aria-pressed={days === 7} onClick={() => setDays(7)}>7 days</button>
          <button type="button" aria-pressed={days === 14} onClick={() => setDays(14)}>14 days</button>
        </div>
      </div>
      {unavailable ? <p className="chart-unavailable"><ReceiptText size={20} aria-hidden="true"/> {loading ? 'Loading activity…' : 'Activity unavailable'}</p> : <ol
        className={'activity-chart' + (days === 14 ? ' activity-chart-wide' : '')}
        aria-label="Daily payment counts">
        {series.map(({ date, count }, index) => {
          const description = fullDate.format(date) + ' · ' + count + (count === 1 ? ' payment' : ' payments');
          return <li key={date.toDateString()} aria-label={description} title={description}>
            <div className="chart-track" aria-hidden="true">
              <span className={index === days - 1 ? 'chart-bar chart-today' : 'chart-bar'}
                style={{ height: count ? (count / highest * 100) + '%' : '3px' }}/>
            </div>
            <span className="chart-date" aria-hidden="true">{shortDate.format(date)}</span>
          </li>;
        })}
      </ol>}
      <p className="chart-caption">Based on the latest 100 payments.</p>
    </article>
  </section>;
}
