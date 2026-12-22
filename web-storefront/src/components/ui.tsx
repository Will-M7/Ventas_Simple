"use client";
import Image from "next/image";
import { AnimatedNumber, useHeader } from "./motion";
import Link from "next/link";
import { api } from "@/lib/api";
import { selectedStore } from "@/lib/storage";
import { MapPin, Package, Clock, Check, Copy } from "lucide-react";
import { useEffect, useState } from "react";
import { formatPEN, type Order, type Store } from "@/lib/domain";
export function Brand() {
  return (
    <Link href="/" className="brand" aria-label="Mayis, elegir sucursal">
      <span className="brand-icon">
        <Image
          src="/images/brand/Mayis_Logo.jpeg"
          width={96}
          height={96}
          alt=""
          unoptimized
        />
      </span>
      mayis
    </Link>
  );
}
export function Header() {
  return (
    <header ref={useHeader()} className="site-header">
      <div className="container flex items-center justify-between gap-4">
        <Brand />
        <Link href="/seguimiento" className="text-link">
          <Package size={18} /> Seguir mi pedido
        </Link>
      </div>
    </header>
  );
}
export function Footer({ store }: { store?: Store | null }) {
  const [saved, setSaved] = useState<Store | null>(null);
  useEffect(() => {
    if (store) return;
    const controller = new AbortController();
    try {
      const id = selectedStore();
      if (id)
        api
          .stores(controller.signal)
          .then((data) => {
            if (!controller.signal.aborted)
              setSaved(data.items.find((item) => item.id === id) ?? null);
          })
          .catch(() => {
            /* Main content provides the actionable retry banner. */
          });
    } catch {
      /* Storage is optional for browsing. */
    }
    return () => controller.abort();
  }, [store]);
  const branch = store ?? saved;
  return (
    <footer className="container footer">
      <Brand />
      {branch ? (
        <div>
          <strong>{branch.name}</strong>
          {branch.address && <p>{branch.address}</p>}
          {branch.phone && <p>Teléfono: {branch.phone}</p>}
        </div>
      ) : (
        <p>Elige una sucursal para ver precios y disponibilidad.</p>
      )}
      <nav aria-label="Enlaces de sucursal">
        <Link href="/seguimiento">Seguimiento de pedidos</Link>
        <span> · </span>
        <Link href="/">Cambiar sucursal</Link>
      </nav>
    </footer>
  );
}
export function Notice({
  children,
  error = false,
}: {
  children: React.ReactNode;
  error?: boolean;
}) {
  return (
    <div
      role={error ? "alert" : "status"}
      className={`notice ${error ? "error" : ""}`}
    >
      {children}
    </div>
  );
}
export function Loading({
  layout = "panel",
}: {
  layout?: "panel" | "store" | "product";
}) {
  return (
    <div className={`loading ${layout}-grid`} role="status">
      <span className="sr-only">Estamos preparando tu tienda…</span>
      {Array.from(
        { length: layout === "product" ? 4 : layout === "store" ? 3 : 1 },
        (_, index) => (
          <div className="skeleton" key={index} aria-hidden>
            <i />
            <i />
            <i />
          </div>
        ),
      )}
    </div>
  );
}
export function Empty({
  title,
  children,
}: {
  title: string;
  children?: React.ReactNode;
}) {
  return (
    <div className="empty">
      <Package size={40} />
      <h2>{title}</h2>
      {children}
    </div>
  );
}
export function Deadline({ order }: { order: Order }) {
  const [now, setNow] = useState<number | null>(null);
  useEffect(() => {
    setNow(Date.now());
    const id = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(id);
  }, []);
  const seconds =
    now === null
      ? null
      : Math.max(0, Math.floor((Date.parse(order.expires_at) - now) / 1000));
  const time =
    seconds === null
      ? "—"
      : `${Math.floor(seconds / 60)
          .toString()
          .padStart(2, "0")}:${(seconds % 60).toString().padStart(2, "0")}`;
  return (
    <div className="deadline">
      <Clock size={22} />
      <div>
        <strong>
          {seconds === 0
            ? "Plazo de pago finalizado"
            : `Tiempo para pagar · ${time}`}
        </strong>
        <p>
          Límite:{" "}
          {now === null
            ? "…"
            : new Date(order.expires_at).toLocaleString("es-PE", {
                dateStyle: "medium",
                timeStyle: "short",
              })}
          . {seconds === 0 ? "Actualiza para confirmar el estado." : ""}
        </p>
      </div>
    </div>
  );
}
export function OrderSummary({ order }: { order: Order }) {
  return (
    <div className="order-summary">
      <h3>Resumen del pedido</h3>
      {order.items.map((item) => (
        <div className="summary-line" key={item.product_id}>
          <span>
            {item.quantity} × {item.name}
          </span>
          <strong>{formatPEN(item.subtotal_cents)}</strong>
        </div>
      ))}
      <div className="summary-total">
        <span>Total</span>
        <strong>
          <AnimatedNumber value={order.total_cents} money />
        </strong>
      </div>
      <p className="muted flex gap-2">
        <MapPin size={17} />
        {order.store.name} · {order.store.address || order.store.code}
      </p>
    </div>
  );
}
export function CopyCode({ code }: { code: string }) {
  const [message, setMessage] = useState("");
  return (
    <div>
      <div className="code-row">
        <code>{code}</code>
        <button
          className="button secondary copy-code"
          aria-label="Copiar código"
          onClick={async () => {
            try {
              if (navigator.clipboard?.writeText) {
                await navigator.clipboard.writeText(code);
              } else {
                // Android over LAN HTTP has no Clipboard API; preserve user activation.
                const field = document.createElement("textarea");
                field.value = code;
                field.style.position = "fixed";
                field.style.opacity = "0";
                document.body.appendChild(field);
                try {
                  field.select();
                  if (!document.execCommand("copy"))
                    throw new Error("copy failed");
                } finally {
                  field.remove();
                }
              }
              setMessage("¡Copiado!");
            } catch {
              setMessage("Selecciona el código y cópialo manualmente.");
            }
          }}
        >
          {message === "¡Copiado!" ? (
            <Check className="done" size={19} />
          ) : (
            <Copy size={19} />
          )}
          {message === "¡Copiado!" ? "¡Copiado!" : "Copiar código"}
        </button>
      </div>
      <span className="small" aria-live="polite">
        {message}
      </span>
    </div>
  );
}
