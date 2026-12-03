import { useEffect, useRef, useState } from 'react';
import { ChevronRight, CreditCard, Layers, Menu, PlayCircle, X } from 'lucide-react';
import { Brand } from './brand';

const links = [
  { href: '#features', label: 'Features', icon: Layers },
  { href: '#payment-methods', label: 'Payment methods', icon: CreditCard },
  { href: '#payment-demo', label: 'Payment demo', icon: PlayCircle },
];

export function LandingHeader() {
  const [expanded, setExpanded] = useState(false);
  const menu = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!expanded) return;
    function closeOutside(event: PointerEvent) {
      if (event.target instanceof Node && !menu.current?.contains(event.target)) setExpanded(false);
    }
    document.addEventListener('pointerdown', closeOutside);
    return () => document.removeEventListener('pointerdown', closeOutside);
  }, [expanded]);

  return <header className="landing-header landing-wrap">
    <Brand/>
    <nav className="landing-header-actions" aria-label="Main navigation">
      <a className="landing-link" href="/dashboard">Merchant dashboard</a>
      <div className="landing-menu" ref={menu}
        onBlur={event => { if (!event.currentTarget.contains(event.relatedTarget)) setExpanded(false); }}
        onKeyDown={event => {
          if (expanded && event.key === 'Escape') {
            setExpanded(false);
            trigger.current?.focus();
          }
        }}>
        <button type="button" className="landing-menu-toggle" ref={trigger} aria-label="Explore TrackwayPay"
          aria-controls="landing-menu-panel" aria-expanded={expanded} onClick={() => setExpanded(open => !open)}>
          {expanded ? <X size={19} aria-hidden="true"/> : <Menu size={19} aria-hidden="true"/>}
        </button>
        <div className="landing-menu-panel" id="landing-menu-panel" hidden={!expanded}>
          {links.map(({ href, label, icon: Icon }) => <a key={href} href={href} onClick={() => setExpanded(false)}>
            <span className="landing-menu-icon"><Icon size={17} aria-hidden="true"/></span>
            <span>{label}</span>
            <ChevronRight className="landing-menu-arrow" size={15} aria-hidden="true"/>
          </a>)}
        </div>
      </div>
    </nav>
  </header>;
}
