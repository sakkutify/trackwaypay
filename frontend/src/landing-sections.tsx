import { useEffect, useState } from 'react';
import type { Ref } from 'react';
import { BookOpen, Check, CreditCard, Layers, Repeat2, Webhook } from 'lucide-react';
import { Brand } from './brand';

const features = [
  {
    title: 'Safe payment retries',
    description: 'A request with the same idempotency key returns its original result, even after a timeout.',
    detail: 'Idempotency-Key',
    icon: Repeat2,
  },
  {
    title: 'Event-driven settlement',
    description: 'A worker consumes capture events from Kafka and posts settlement asynchronously.',
    detail: 'Capture → Kafka → Settlement',
    icon: Layers,
  },
  {
    title: 'Double-entry ledger',
    description: 'Inspect the balanced debit and credit entries behind capture, settlement and refunds.',
    detail: 'Debit = Credit',
    icon: BookOpen,
  },
  {
    title: 'Signed merchant webhooks',
    description: 'Follow delivery attempts and replay failed notifications from the merchant dashboard.',
    detail: 'Delivery history & replay',
    icon: Webhook,
  },
];

const networks = [
  {
    id: 'visa', name: 'Visa', example: 'Debit card', lastFour: '4242',
    scenario: {
      title: 'Successful payment',
      description: 'See a sample payment get approved, captured and settled.',
      steps: [
        { label: 'Authorized', detail: 'The simulator approved the payment and reserved the funds.' },
        { label: 'Captured', detail: 'The capture journal was posted and a merchant webhook was queued.' },
        { label: 'Settled', detail: 'The settlement journal was posted after the worker processed the capture event.' },
      ],
    },
  },
  {
    id: 'mastercard', name: 'Mastercard', example: 'Credit card', lastFour: '5100',
    scenario: {
      title: 'Retry after a timeout',
      description: 'See how the same request key recovers the original result.',
      steps: [
        { label: 'Timed out', detail: 'The authorization was recorded, but the client received an HTTP 504.' },
        { label: 'Retried', detail: 'The client sent the same request again with the original idempotency key.' },
        { label: 'Recovered', detail: 'The original authorization was returned. There is still one payment and one authorization.' },
      ],
    },
  },
  {
    id: 'rupay', name: 'RuPay', example: 'Debit card', lastFour: '6080',
    scenario: {
      title: 'Declined payment',
      description: 'See what the merchant gets when authorization is declined.',
      steps: [
        { label: 'Submitted', detail: 'The merchant submitted a sandbox authorization request.' },
        { label: 'Declined', detail: 'The simulator declined the request. The merchant sees the decline, and no capture or settlement is posted.' },
      ],
    },
  },
] as const;

export function Features({ sectionRef }: { sectionRef: Ref<HTMLElement> }) {
  return <section className="landing-section feature-section" id="features" ref={sectionRef} aria-labelledby="features-title">
    <div className="landing-section-heading">
      <h2 id="features-title">Built for the payment lifecycle.</h2>
      <p>See how TrackwayPay handles the work behind each transaction.</p>
    </div>
    <div className="feature-grid">
      {features.map(({ title, description, detail, icon: Icon }) => <article className="feature-tile" key={title}>
        <span className="feature-icon"><Icon size={21} aria-hidden="true"/></span>
        <div><h3>{title}</h3><p>{description}</p></div>
        <span className="feature-detail">{detail}</span>
      </article>)}
    </div>
  </section>;
}

export function PaymentMethods({ sectionRef }: { sectionRef: Ref<HTMLElement> }) {
  const [network, setNetwork] = useState<(typeof networks)[number]>(networks[0]);
  const [step, setStep] = useState(-1);
  const { scenario } = network;
  const activeStep = scenario.steps[step];
  const running = step >= 0 && step < scenario.steps.length - 1;

  useEffect(() => {
    if (!running) return;
    const timer = window.setTimeout(() => setStep(step + 1), 1100);
    return () => window.clearTimeout(timer);
  }, [running, step, scenario]);

  return <section className="landing-section methods-section" id="payment-methods" ref={sectionRef} aria-labelledby="methods-title">
    <div className="landing-section-heading">
      <h2 id="methods-title">Explore card payments.</h2>
      <p>Try three different payment scenarios using sample cards.</p>
    </div>
    <div className="methods-panel">
      <div className="network-controls">
        <h3>Choose a card network</h3>
        <div className="network-picker" role="group" aria-label="Card network">
          {networks.map(option => <button key={option.id} type="button" aria-pressed={network.id === option.id}
            onClick={() => {
              if (network.id === option.id) return;
              setNetwork(option);
              setStep(-1);
            }}>
            <CreditCard size={19} aria-hidden="true"/><span>{option.name}</span>
            {network.id === option.id && <Check className="network-check" size={17} aria-hidden="true"/>}
          </button>)}
        </div>
        <p className="network-note">Sandbox examples. No real charges.</p>
        <div className="network-simulation">
          <h3>{scenario.title}</h3>
          <p>{scenario.description}</p>
          <button className="landing-link network-run" type="button" disabled={running}
            onClick={() => setStep(0)}>{running ? 'Running…' : step < 0 ? 'Run ' + network.name + ' demo' : 'Replay ' + network.name + ' demo'}</button>
          <div className="network-result" role="status">
            {activeStep && <div key={network.id + '-' + step}>
              <span className="network-result-stage" data-declined={activeStep.label === 'Declined'}>{activeStep.label}</span>
              <p>{activeStep.detail}</p>
            </div>}
          </div>
        </div>
      </div>
      <div className="network-preview">
        <div className="network-card" data-network={network.id} key={network.id}>
          <div className="network-card-header"><span>TrackwayPay</span><span>{network.example}</span></div>
          <span className="network-card-chip" aria-hidden="true"/>
          <div className="network-card-footer"><span>•••• {network.lastFour}</span><strong>{network.name}</strong></div>
        </div>
      </div>
    </div>
  </section>;
}

export function LandingFooter() {
  return <footer className="landing-footer">
    <div className="landing-wrap">
      <div className="footer-content">
        <div className="footer-brand">
          <Brand/>
          <p>A payment processing sandbox for following transactions from checkout to settlement.</p>
        </div>
        <nav className="footer-links" aria-label="Footer navigation">
          <div>
            <h2>Explore</h2>
            <a className="landing-nav-link" href="#features">Features</a>
            <a className="landing-nav-link" href="#payment-methods">Payment methods</a>
          </div>
          <div>
            <h2>Sandbox</h2>
            <a className="landing-nav-link" href="#payment-demo">Payment demo</a>
            <a className="landing-nav-link" href="/dashboard">Merchant dashboard</a>
          </div>
        </nav>
      </div>
      <div className="footer-bottom">© {new Date().getFullYear()} TrackwayPay</div>
    </div>
  </footer>;
}
