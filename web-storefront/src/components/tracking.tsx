"use client";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  Check,
  Clock,
  Package,
  ShoppingBag,
  RefreshCw,
  Search,
  XCircle,
} from "lucide-react";
import { api } from "@/lib/api";
import { normalizePhone, type Order, type Receipt } from "@/lib/domain";
import { recentReceipts } from "@/lib/storage";
import {
  Header,
  Footer,
  Notice,
  Loading,
  Deadline,
  OrderSummary,
  CopyCode,
} from "./ui";
const steps = [
  [
    "PENDIENTE_PAGO",
    "Pendiente de pago",
    "Esperamos la confirmación de tu pago.",
    Clock,
  ],
  [
    "PAGADO_RESERVADO",
    "Pago confirmado",
    "Tu stock ya está separado en tienda.",
    Check,
  ],
  [
    "LISTO_RECOJO",
    "Listo para recoger",
    "Tu pedido está preparado. Acércate a la sucursal.",
    ShoppingBag,
  ],
  [
    "ENTREGADO",
    "Pedido entregado",
    "Gracias por comprar con nosotros.",
    Package,
  ],
] as const;
export function Tracking() {
  const [code, setCode] = useState("");
  const [phone, setPhone] = useState("");
  const [order, setOrder] = useState<Order | null>(null);
  const [recent, setRecent] = useState<Receipt[]>([]);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [auto, setAuto] = useState(false);
  const [credentials, setCredentials] = useState<{
    code: string;
    phone: string;
  } | null>(null);
  const [updated, setUpdated] = useState("");
  const activeRequest = useRef(0);
  const inFlight = useRef(false);
  const lookup = useCallback(
    async (c: string, p: string, automatic = false) => {
      if (inFlight.current) return;
      let normalized: string;
      try {
        normalized = normalizePhone(p);
        if (!c.trim()) throw new Error("Ingresa el código de tu pedido.");
      } catch (e) {
        setError((e as Error).message);
        return;
      }
      inFlight.current = true;
      const request = ++activeRequest.current;
      setBusy(true);
      setError("");
      try {
        const found = await api.order(c.trim().toUpperCase(), normalized);
        if (request !== activeRequest.current) return;
        setOrder(found);
        setCredentials({ code: c.trim().toUpperCase(), phone: normalized });
        setUpdated(new Date().toLocaleTimeString("es-PE"));
      } catch (e) {
        if (request === activeRequest.current) {
          setError((e as Error).message);
          if (!automatic) {
            setOrder(null);
            setCredentials(null);
          }
        }
      } finally {
        inFlight.current = false;
        if (request === activeRequest.current) setBusy(false);
      }
    },
    [],
  );
  useEffect(() => {
    try {
      const list = recentReceipts();
      setRecent(list);
      const requested = new URLSearchParams(window.location.search).get("code");
      const saved = requested
        ? list.find((r) => r.order.order_code === requested)
        : list[0];
      if (saved) {
        setCode(saved.order.order_code);
        setPhone(saved.phone);
        void lookup(saved.order.order_code, saved.phone);
      } else if (requested) setCode(requested);
    } catch {
      setError(
        "No pudimos leer los pedidos guardados. Puedes consultar usando tu código y teléfono.",
      );
    }
  }, [lookup]);
  const isActive =
    order && steps.slice(0, 3).some((s) => s[0] === order.status);
  useEffect(() => {
    if (!auto || !isActive || !credentials) return;
    const timer = setInterval(() => {
      if (document.visibilityState === "visible")
        void lookup(credentials.code, credentials.phone, true);
    }, 15000);
    return () => clearInterval(timer);
  }, [auto, isActive, credentials, lookup]);
  const current = steps.findIndex((s) => s[0] === order?.status);
  const ended = order?.status === "EXPIRADO" || order?.status === "CANCELADO";
  return (
    <>
      <Header />
      <main className="container tracking-main">
        <div className="tracking-heading">
          <span className="eyebrow">CONTIGO EN CADA PASO</span>
          <h1>¿Cómo va tu pedido?</h1>
          <p>Ten a mano tu código y el teléfono que usaste al comprar.</p>
        </div>
        <div className="tracking-grid">
          <aside>
            <form
              className="tracking-form"
              onSubmit={(e) => {
                e.preventDefault();
                void lookup(code, phone);
              }}
            >
              <h2>
                <Search size={22} /> Encuentra tu pedido
              </h2>
              <label>
                Código de pedido
                <input
                  required
                  maxLength={30}
                  autoCapitalize="characters"
                  spellCheck={false}
                  value={code}
                  onChange={(e) => setCode(e.target.value)}
                  placeholder="WEB-…"
                />
              </label>
              <label>
                Teléfono de contacto
                <input
                  type="tel"
                  autoComplete="tel"
                  required
                  maxLength={40}
                  value={phone}
                  onChange={(e) => setPhone(e.target.value)}
                  placeholder="El que registraste en tu pedido"
                />
              </label>
              <button className="button wide" aria-busy={busy} disabled={busy}>
                {busy ? "Consultando…" : "Consultar pedido"}
              </button>
              <p className="small">
                Tu teléfono permite consultar tu pedido de forma privada.
              </p>
            </form>
            {recent.length > 0 && (
              <div className="recent-orders">
                <h3>Pedidos en este dispositivo</h3>
                {recent.map((r) => (
                  <button
                    key={r.order.order_code}
                    onClick={() => {
                      setCode(r.order.order_code);
                      setPhone(r.phone);
                      void lookup(r.order.order_code, r.phone);
                    }}
                  >
                    <span>{r.order.store.name}</span>
                    <code>{r.order.order_code}</code>
                  </button>
                ))}
              </div>
            )}
          </aside>
          <section>
            {error && <Notice error>{error}</Notice>}
            {order ? (
              <div className="tracking-result">
                <div className="tracking-result-head">
                  <span className="eyebrow">{order.store.name}</span>
                  <CopyCode code={order.order_code} />
                </div>
                {ended ? (
                  <div className="ended">
                    <XCircle size={30} />
                    <h2>
                      {order.status === "EXPIRADO"
                        ? "Este pedido venció"
                        : "Este pedido fue anulado"}
                    </h2>
                    <p>
                      {order.status === "EXPIRADO"
                        ? "El plazo de pago terminó. Puedes crear un nuevo pedido consultando la disponibilidad actual."
                        : "Contacta a la sucursal si necesitas más información."}
                    </p>
                  </div>
                ) : (
                  <ol className="timeline" key={order.order_code}>
                    {steps.map(([status, title, description, Icon], index) => (
                      <li
                        key={status}
                        className={`${index <= current ? "complete" : ""} ${index === current ? "current" : ""}`}
                      >
                        <span className="timeline-icon">
                          <Icon size={20} />
                        </span>
                        <div>
                          <h3>{title}</h3>
                          <p>{description}</p>
                          {index === current && (
                            <span className="status-tag">Estado actual</span>
                          )}
                        </div>
                      </li>
                    ))}
                  </ol>
                )}
                {order.status === "PENDIENTE_PAGO" && (
                  <Deadline order={order} />
                )}
                <div className="refresh-controls">
                  <button
                    className="button secondary"
                    aria-busy={busy}
                    disabled={busy}
                    onClick={() =>
                      credentials &&
                      void lookup(credentials.code, credentials.phone, true)
                    }
                  >
                    <RefreshCw size={17} />
                    {busy ? "Actualizando…" : "Actualizar estado"}
                  </button>
                  {isActive && (
                    <label>
                      <input
                        type="checkbox"
                        checked={auto}
                        onChange={(e) => setAuto(e.target.checked)}
                      />{" "}
                      Cada 15 segundos
                    </label>
                  )}
                  <span className="small">Última consulta: {updated}</span>
                </div>
                <OrderSummary order={order} />
              </div>
            ) : busy ? (
              <Loading />
            ) : (
              <div className="tracking-empty">
                <Package size={65} strokeWidth={1} />
                <h2>
                  Tu pedido tiene una historia.
                  <br />
                  Síguela aquí.
                </h2>
                <p>
                  Te mostramos desde la confirmación del pago hasta el momento
                  de recogerlo.
                </p>
              </div>
            )}
          </section>
        </div>
      </main>
      <Footer store={order?.store} />
    </>
  );
}
