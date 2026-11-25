import { useEffect, useRef } from 'react';
import artwork from './assets/payment-cards.webp';
import './page-scene.css';

export function PageScene() {
  const image = useRef<HTMLImageElement>(null);
  const pointer = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const cards = image.current;
    const graphic = pointer.current;
    if (!cards || !graphic) return;
    const motion = window.matchMedia('(prefers-reduced-motion: reduce)');
    const mouse = window.matchMedia('(any-hover: hover) and (any-pointer: fine)');
    let scrollFrame = 0;
    let pointerFrame = 0;
    let x = 0;
    let y = 0;

    function drawScroll() {
      scrollFrame = 0;
      const max = document.documentElement.scrollHeight - window.innerHeight;
      const progress = max > 0 ? Math.min(1, Math.max(0, window.scrollY / max)) : 0;
      cards?.style.setProperty('--scene-progress', String(progress));
    }

    function queueScroll() {
      if (!scrollFrame && !motion.matches) scrollFrame = window.requestAnimationFrame(drawScroll);
    }

    function drawPointer() {
      pointerFrame = 0;
      if (!graphic) return;
      graphic.style.transform = 'translate3d(' + x + 'px, ' + y + 'px, 0)';
      graphic.dataset.visible = 'true';
    }

    function movePointer(event: PointerEvent) {
      if (event.pointerType !== 'mouse') { hidePointer(); return; }
      if (motion.matches || !mouse.matches) return;
      x = event.clientX;
      y = event.clientY;
      if (!pointerFrame) pointerFrame = window.requestAnimationFrame(drawPointer);
    }

    function hidePointer() {
      window.cancelAnimationFrame(pointerFrame);
      pointerFrame = 0;
      if (graphic) delete graphic.dataset.visible;
    }

    function onMotionPreferenceChange() {
      hidePointer();
      queueScroll();
    }

    const resize = new ResizeObserver(queueScroll);
    resize.observe(document.body);
    queueScroll();
    window.addEventListener('scroll', queueScroll, { passive: true });
    window.addEventListener('resize', queueScroll);
    window.addEventListener('pointermove', movePointer, { passive: true });
    document.documentElement.addEventListener('pointerleave', hidePointer);
    window.addEventListener('blur', hidePointer);
    motion.addEventListener('change', onMotionPreferenceChange);
    mouse.addEventListener('change', hidePointer);
    return () => {
      resize.disconnect();
      window.cancelAnimationFrame(scrollFrame);
      hidePointer();
      window.removeEventListener('scroll', queueScroll);
      window.removeEventListener('resize', queueScroll);
      window.removeEventListener('pointermove', movePointer);
      document.documentElement.removeEventListener('pointerleave', hidePointer);
      window.removeEventListener('blur', hidePointer);
      motion.removeEventListener('change', onMotionPreferenceChange);
      mouse.removeEventListener('change', hidePointer);
    };
  }, []);

  return <>
    <div className="page-scene" aria-hidden="true">
      <img className="scene-artwork" ref={image} src={artwork} alt="" fetchPriority="high" width={1200} height={800}/>
    </div>
    <div className="pointer-graphic" ref={pointer} aria-hidden="true">
      <span className="pointer-orbit"/>
    </div>
  </>;
}
