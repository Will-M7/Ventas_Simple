"use client";

import { useEffect, useLayoutEffect, useRef, type RefObject } from "react";
import { formatPEN } from "@/lib/domain";

const reduce = "(prefers-reduced-motion: reduce)";

export function useHeader() {
  const header = useRef<HTMLElement>(null);
  useEffect(() => {
    const update = () =>
      header.current?.classList.toggle("is-scrolled", window.scrollY > 8);
    update();
    window.addEventListener("scroll", update, { passive: true });
    return () => window.removeEventListener("scroll", update);
  }, []);
  return header;
}

// Observe the actual list children, without adding wrappers to grids or lists.
export function useReveal<T extends HTMLElement>(revision?: unknown) {
  const ref = useRef<T>(null);
  useLayoutEffect(() => {
    const list = ref.current;
    if (
      !list ||
      !("IntersectionObserver" in window) ||
      matchMedia(reduce).matches
    )
      return;
    const observer = new IntersectionObserver(
      (entries) => {
        let index = 0;
        for (const entry of entries) {
          if (!entry.isIntersecting) continue;
          const el = entry.target as HTMLElement;
          el.style.setProperty("--index", String(Math.min(index++, 5)));
          el.classList.remove("awaiting-reveal");
          el.classList.add("revealed");
          observer.unobserve(el);
        }
      },
      { rootMargin: "0px 0px 36px" },
    );
    const children = Array.from(list.children).filter(
      (el) => !el.classList.contains("selection-line"),
    );
    children.forEach((el) => {
      if (!el.classList.contains("revealed")) {
        el.classList.add("awaiting-reveal");
        observer.observe(el);
      }
    });
    return () => {
      observer.disconnect();
      children.forEach((el) => el.classList.remove("awaiting-reveal"));
    };
  }, [revision]);
  return ref;
}

// Always expose the exact value to assistive technology, including mid-transition.
export function AnimatedNumber({
  value,
  money = false,
}: {
  value: number;
  money?: boolean;
}) {
  const element = useRef<HTMLSpanElement>(null);
  const current = useRef(money ? 0 : value);
  const format = money ? formatPEN : String;
  useLayoutEffect(() => {
    const el = element.current!;
    const from = current.current;
    const media = matchMedia(reduce);
    const start = performance.now();
    let frame = 0;
    function draw(now: number) {
      const t =
        media.matches || from === value
          ? 1
          : Math.min(1, Math.max(0, (now - start) / 360));
      // Solve the x component of cubic-bezier(.22,1,.36,1).
      let lo = 0,
        hi = 1;
      for (let i = 0; i < 12; i++) {
        const u = (lo + hi) / 2;
        if (u * (0.66 + u * (-0.24 + 0.58 * u)) < t) lo = u;
        else hi = u;
      }
      current.current =
        t === 1
          ? value
          : Math.round(from + (value - from) * (1 - (1 - lo) ** 3));
      el.textContent = format(current.current);
      if (t < 1) frame = requestAnimationFrame(draw);
    }
    draw(start);
    return () => cancelAnimationFrame(frame);
  }, [value, format]);
  return (
    <span aria-label={format(value)} role="group">
      <span aria-hidden ref={element}>
        {format(value)}
      </span>
    </span>
  );
}

// Translate and scale a fixed line, so variable-width tabs never animate layout.
export function SelectionLine({ selected }: { selected: string }) {
  const ref = useRef<HTMLSpanElement>(null);
  useLayoutEffect(() => {
    const line = ref.current!;
    const parent = line.parentElement!;
    function measure() {
      const active = parent.querySelector<HTMLElement>(
        ".selected, .chosen, [data-highlighted]",
      );
      line.hidden = !active;
      if (!active) return;
      const card = active.classList.contains("store-card");
      const inset = card ? 20 : 0;
      const y = card ? active.offsetTop + active.offsetHeight - 4 : 0;
      line.style.transform = `translate3d(${active.offsetLeft + inset}px,${y}px,0) scaleX(${active.offsetWidth - inset * 2})`;
    }
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(parent);
    for (const child of parent.children)
      if (child !== line) observer.observe(child);
    return () => observer.disconnect();
  }, [selected]);
  return <span ref={ref} className="selection-line" aria-hidden />;
}

export function useParallax(surface: RefObject<HTMLDivElement | null>) {
  useEffect(() => {
    const scene = surface.current!;
    const area = scene.parentElement!;
    const enabled = matchMedia(
      "(hover: hover) and (pointer: fine) and (prefers-reduced-motion: no-preference)",
    );
    let frame = 0,
      x = 0,
      y = 0,
      tx = 0,
      ty = 0;
    function tick() {
      x += (tx - x) * 0.1;
      y += (ty - y) * 0.1;
      scene.style.setProperty("--x", String(x));
      scene.style.setProperty("--y", String(y));
      frame =
        Math.abs(tx - x) + Math.abs(ty - y) > 0.001
          ? requestAnimationFrame(tick)
          : 0;
    }
    function move(event?: PointerEvent) {
      if (!enabled.matches) return;
      const rect = area.getBoundingClientRect();
      tx = event ? (2 * (event.clientX - rect.left)) / rect.width - 1 : 0;
      ty = event ? (2 * (event.clientY - rect.top)) / rect.height - 1 : 0;
      if (!frame) frame = requestAnimationFrame(tick);
    }
    const reset = () => move();
    function stop() {
      cancelAnimationFrame(frame);
      frame = x = y = tx = ty = 0;
      scene.style.removeProperty("--x");
      scene.style.removeProperty("--y");
    }
    enabled.addEventListener("change", stop);
    area.addEventListener("pointermove", move);
    area.addEventListener("pointerleave", reset);
    return () => {
      stop();
      enabled.removeEventListener("change", stop);
      area.removeEventListener("pointermove", move);
      area.removeEventListener("pointerleave", reset);
    };
  }, [surface]);
}
