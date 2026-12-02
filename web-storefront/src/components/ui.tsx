"use client";
import Link from "next/link";
import { ShoppingBag, MapPin, Package, Clock, Check, Copy } from "lucide-react";
import { useEffect, useState } from "react";
import { formatPEN, type Order } from "@/lib/domain";
export function Brand() {
  return (
    <Link href="/" className="brand" aria-label="Cerca, elegir sucursal">
      <span className="brand-icon">
        <ShoppingBag size={22} />
      </span>
      cerca<span className="brand-dot">.</span>
    </Link>
  );
}
export function Header() {
  return (
    <header className="site-header">
      <div className="container flex items-center justify-between gap-4">
        <Brand />
        <Link href="/seguimiento" className="text-link">
          <Package size={18} /> Seguir mi pedido
        </Link>
      </div>
    </header>
  );
}
export function Footer() {
  return (
    <footer className="container footer">
      <Brand />
      <p>Tu tienda, más cerca. Compra online y recoge en tu sucursal.</p>
      <span>Precios y disponibilidad por tienda.</span>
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
export function Loading() {
  return (
    <div className="loading" role="status">
      <span className="spinner" /> Estamos preparando tu tienda…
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
export function BagArt() {
  return (
    <div className="bag-scene" aria-hidden="true">
      <span className="art-circle" />
      <div className="art-leaf leaf-one" />
      <div className="art-leaf leaf-two" />
      <div className="art-bottle" />
      <div className="art-box" />
      <div className="art-bag">
        <ShoppingBag size={68} strokeWidth={1} />
        <span>cerca.</span>
      </div>
      <span className="art-spark spark-one">✦</span>
      <span className="art-spark spark-two">✦</span>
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
        <strong>{formatPEN(order.total_cents)}</strong>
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
          className="icon-button"
          aria-label="Copiar código"
          onClick={async () => {
            try {
              await navigator.clipboard.writeText(code);
              setMessage("Código copiado");
            } catch {
              setMessage("Selecciona el código y cópialo manualmente.");
            }
          }}
        >
          {message === "Código copiado" ? (
            <Check size={19} />
          ) : (
            <Copy size={19} />
          )}
        </button>
      </div>
      <span className="small" aria-live="polite">
        {message}
      </span>
    </div>
  );
}
