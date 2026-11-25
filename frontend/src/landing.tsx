import { useEffect, useRef, useState } from 'react';
import { Activity, Check, CreditCard, Landmark, Play, RefreshCw, Webhook } from 'lucide-react';
import { Brand } from './brand';
import { Features, LandingFooter, PaymentMethods } from './landing-sections';
import './landing.css';
import './landing-sections.css';

const inr = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });
const order = 'TW-1042';
const stageDuration = 1900;
const stages = [
  {
    name: 'Authorize',
    status: 'Authorized',
    description: 'The payment is approved and funds are held. The merchant can now capture the payment.',
    postings: [],
    delivery: '',
    icon: CreditCard,
  },
  {
    name: 'Capture',
    status: 'Captured',
    description: 'Capture posts a balanced journal and queues a signed webhook so the store can mark the order paid.',
    postings: ['Processor receivable', 'Merchant payable'],
    delivery: 'Capture delivered · HTTP 204',
    icon: Activity,
  },
  {
    name: 'Settle',
    status: 'Settled',
    description: 'The worker consumes the capture event from Kafka and clears the outstanding merchant balance.',
    postings: ['Merchant payable', 'Processor receivable'],
    delivery: 'Settlement delivered · HTTP 204',
    icon: Landmark,
  },
];

export function Landing() {
  const [amount] = useState(() => inr.format((50_000 + Math.floor(Math.random() * 950_000)) / 100));
  const [demo, setDemo] = useState({ step: 0, playing: false, started: false });
  const landing = useRef<HTMLDivElement>(null);
  const featureSection = useRef<HTMLElement>(null);
  const methodsSection = useRef<HTMLElement>(null);
  const heroSection = useRef<HTMLElement>(null);
  const demoSection = useRef<HTMLElement>(null);

  useEffect(() => {
    if (!demo.playing) return;
    const timer = window.setTimeout(() => setDemo(current => {
      const step = current.step + 1;
      return { ...current, step, playing: step < stages.length - 1 };
    }), stageDuration);
    return () => window.clearTimeout(timer);
  }, [demo.step, demo.playing]);

  useEffect(() => {
    const page = landing.current;
    const hero = heroSection.current;
    const sections = [featureSection.current, methodsSection.current, demoSection.current];
    if (!page || !hero) return;
    const motion = window.matchMedia('(prefers-reduced-motion: reduce)');
    const clamp = (progress: number) => Math.min(1, Math.max(0, progress));
    let frame = 0;

    function draw() {
      frame = 0;
      if (motion.matches || !page || !hero) return;
      const viewport = window.innerHeight;
      const heroProgress = clamp(window.scrollY / hero.offsetHeight);
      const progress = sections.map(section => section && clamp((viewport * .96 - section.getBoundingClientRect().top) / (viewport * .64)));
      page.style.setProperty('--hero-scroll', String(heroProgress));
      sections.forEach((section, index) => section?.style.setProperty('--section-scroll', String(progress[index])));
    }

    function schedule() {
      if (!frame && !motion.matches) frame = window.requestAnimationFrame(draw);
    }

    draw();
    window.addEventListener('scroll', schedule, { passive: true });
    window.addEventListener('resize', schedule);
    motion.addEventListener('change', schedule);
    return () => {
      window.cancelAnimationFrame(frame);
      window.removeEventListener('scroll', schedule);
      window.removeEventListener('resize', schedule);
      motion.removeEventListener('change', schedule);
    };
  }, []);

  function runDemo() {
    setDemo({ step: 0, playing: true, started: true });
    demoSection.current?.focus({ preventScroll: true });
    demoSection.current?.scrollIntoView({ block: 'start' });
  }

  const stage = stages[demo.step];

  return <div className="landing" ref={landing}>
    <header className="landing-header landing-wrap">
      <Brand/>
      <nav className="landing-header-actions" aria-label="TrackwayPay">
        <a className="landing-nav-link" href="#features">Features</a>
        <a className="landing-nav-link" href="#payment-methods">Payment methods</a>
        <a className="landing-nav-link" href="#payment-demo">Payment demo</a>
        <a className="landing-link" href="/dashboard">Merchant dashboard</a>
      </nav>
    </header>
    <main className="landing-wrap">
      <section className="landing-hero" ref={heroSection} aria-labelledby="hero-title">
        <div className="hero-copy">
          <p className="hero-label"><span/> Payment processing sandbox</p>
          <h1 id="hero-title">Follow the <em>money.</em></h1>
          <p className="hero-description">See what happens after checkout, from the first authorization to the final settlement.</p>
          <button className="demo-cta" type="button" onClick={runDemo}><Play size={17} fill="currentColor" aria-hidden="true"/> Run payment demo</button>
        </div>
        <div className="hero-receipt-wrap">
          <div className="hero-receipt">
            <div className="hero-receipt-top"><span>Sample payment</span><CreditCard size={18} aria-hidden="true"/></div>
            <strong>{amount}</strong>
            <div className="hero-receipt-bottom">
              <span>{order}</span>
              <span className="hero-receipt-status"><Check size={13} aria-hidden="true"/> Settled</span>
            </div>
          </div>
        </div>
      </section>
      <Features sectionRef={featureSection}/>
      <PaymentMethods sectionRef={methodsSection}/>
      <section className="payment-demo" id="payment-demo" ref={demoSection} tabIndex={-1} aria-labelledby="demo-title">
        <div className="demo-heading">
          <div>
            <h2 id="demo-title">One payment.<br/>Every step.</h2>
            <p>Explore the sample order at your own pace or replay the full flow.</p>
          </div>
          <button className="landing-link demo-replay" type="button" onClick={runDemo} disabled={demo.playing}>
            <RefreshCw size={16} aria-hidden="true"/> {demo.playing ? 'Running demo…' : demo.started ? 'Replay demo' : 'Play demo'}
          </button>
        </div>
        <div className="demo-board">
          <div className="demo-steps" role="group" aria-label="Payment stages">
            {stages.map(({ name, icon: Icon }, index) => <button type="button" key={name}
              aria-pressed={demo.step === index} onClick={() => setDemo({ step: index, playing: false, started: true })}>
              {index < demo.step ? <Check size={18} aria-hidden="true"/> : <Icon size={18} aria-hidden="true"/>}{name}
              {demo.playing && demo.step === index && <span className="demo-step-progress" aria-hidden="true"
                style={{ animationDuration: stageDuration + 'ms' }}/>}
            </button>)}
          </div>
          <div className="demo-data">
            <div className="demo-current">
              <div className="demo-current-top"><span>Order {order}</span><span className="demo-status" role="status">{stage.status}</span></div>
              <strong>{amount}</strong>
              <p key={stage.name} className="demo-stage-description">{stage.description}</p>
            </div>
            <div className="demo-evidence">
              <div className="demo-ledger">
                <h3>Double-entry ledger</h3>
                {stage.postings.length ? <dl>
                  {stage.postings.map((account, index) => <div key={account}>
                    <dt><span>{index === 0 ? 'Debit' : 'Credit'}</span> {account}</dt><dd>{amount}</dd>
                  </div>)}
                </dl> : <p>Entries appear after capture.</p>}
              </div>
              <div className="demo-webhook">
                <Webhook size={19} aria-hidden="true"/>
                <div><h3>Signed merchant webhook</h3><p>{stage.delivery || 'Delivery starts after capture.'}</p></div>
              </div>
            </div>
          </div>
        </div>
      </section>
    </main>
    <LandingFooter/>
  </div>;
}
