"use client";
import Link from "next/link";
import { AnimatedNumber, SelectionLine } from "./motion";
import { orderReference } from "@/lib/order-reference";
import { useEffect, useRef, useState } from "react";
import {
  Check,
  ShieldCheck,
  ShoppingBag,
  Smartphone,
  CreditCard,
  Landmark,
} from "lucide-react";
import { api, ApiError } from "@/lib/api";
import {
  cartTotal,
  formatPEN,
  normalizePhone,
  validateBody,
  type OrderBody,
  type Provider,
  type Receipt,
} from "@/lib/domain";
import { readBasket } from "@/lib/storage";
import { useBasket } from "@/lib/use-basket";
import {
  Header,
  Footer,
  Notice,
  Loading,
  Empty,
  Deadline,
  CopyCode,
  OrderSummary,
} from "./ui";
export function Checkout({ storeId }: { storeId: string }) {
  const { basket, ready, error: storageError, update } = useBasket(storeId);
  const [name, setName] = useState("");
  const [phone, setPhone] = useState("");
  const [doc, setDoc] = useState("");
  const [notes, setNotes] = useState("");
  const [provider, setProvider] = useState<Provider>("YAPE");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [receipt, setReceipt] = useState<Receipt | null>(null);
  const submitting = useRef(false);
  const confirmation = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (receipt) confirmation.current?.focus();
  }, [receipt]);
  useEffect(() => {
    if (!ready) return;
    try {
      if (!basket.ref && !basket.pending && basket.cart.length)
        update((current) => ({
          ...current,
          ref: current.ref || orderReference(),
        }));
      if (basket.pending) {
        setName(basket.pending.customer_name);
        setPhone(basket.pending.customer_phone);
        setDoc(basket.pending.customer_doc || "");
        setNotes(basket.pending.delivery_notes || "");
        setProvider(basket.pending.payment_provider);
      }
      if (!basket.cart.length && !basket.pending && basket.receipts.length)
        setReceipt(basket.receipts[0]);
    } catch (e) {
      setError((e as Error).message);
    }
  }, [
    ready,
    basket.ref,
    basket.pending,
    basket.cart.length,
    basket.receipts,
    update,
  ]);
  async function send(event: React.FormEvent) {
    event.preventDefault();
    if (submitting.current || !ready) return;
    submitting.current = true;
    setBusy(true);
    setError("");
    let body: OrderBody | undefined;
    let sent = false;
    let retry = false;
    try {
      const current = readBasket(storeId);
      retry = !!current.pending;
      body = current.pending || {
        client_order_ref: current.ref || orderReference(),
        customer_name: name.trim(),
        customer_phone: normalizePhone(phone),
        customer_doc: doc.trim() || null,
        delivery_notes: notes.trim() || null,
        payment_provider: provider,
        items: current.cart
          .map((i) => ({
            product_id: i.product.product_id,
            quantity: i.quantity,
          }))
          .sort((a, b) => a.product_id.localeCompare(b.product_id)),
      };
      validateBody(body);
      cartTotal(current.cart);
      // Persist the exact request before sending. A lost response can only retry this body.
      update((current) => ({
        ...current,
        ref: body!.client_order_ref,
        pending: body!,
      }));
      sent = true;
      const order = await api.createOrder(storeId, body);
      const saved: Receipt = {
        order,
        phone: body.customer_phone,
        provider: body.payment_provider,
      };
      update((current) => ({
        ...current,
        cart: [],
        pending: null,
        ref: null,
        receipts: [
          saved,
          ...current.receipts.filter(
            (r) => r.order.order_code !== order.order_code,
          ),
        ].slice(0, 10),
      }));
      setReceipt(saved);
    } catch (e) {
      if (e instanceof ApiError) {
        const rejected =
          [400, 404, 422, 429].includes(e.status) ||
          (e.status === 409 &&
            e.message.startsWith("Stock informativo insuficiente"));
        if (rejected && body && !retry) {
          try {
            update((current) => ({
              ...current,
              pending:
                current.pending?.client_order_ref === body!.client_order_ref
                  ? null
                  : current.pending,
            }));
          } catch {
            /* Keep the immutable request on persistence failure. */
          }
        }
        setError(
          e.status === 409
            ? `No se pudo crear el pedido: ${e.message}. Revisa el carrito y la disponibilidad de la sucursal.`
            : e.message,
        );
      } else
        setError(
          sent
            ? "No pudimos confirmar la respuesta. Conservamos tu pedido: pulsa «Reintentar el mismo pedido» para comprobarlo sin duplicarlo."
            : (e as Error).message,
        );
    } finally {
      setBusy(false);
      submitting.current = false;
    }
  }
  let total = 0;
  let totalError = "";
  try {
    total = cartTotal(basket.cart);
  } catch (e) {
    totalError = (e as Error).message;
  }
  const locked = !!basket.pending;
  return (
    <>
      <Header />
      <main className="container checkout-main">
        <Link className="text-link" href={`/tienda/${storeId}`}>
          Volver a la tienda
        </Link>
        {!ready ? (
          <>
            {storageError ? <Notice error>{storageError}</Notice> : <Loading />}
          </>
        ) : receipt ? (
          <section className="confirmation">
            <div className="success-icon">
              <Check size={35} />
            </div>
            <span className="eyebrow">PEDIDO RECIBIDO</span>
            <h1 ref={confirmation} tabIndex={-1}>
              ¡Gracias por elegir Mayis!
            </h1>
            <p>Guarda tu código y sigue el estado de tu pedido.</p>
            <div className="confirmation-card">
              <label className="field-label">CÓDIGO DE TU PEDIDO</label>
              <CopyCode code={receipt.order.order_code} />
              {receipt.order.status === "PENDIENTE_PAGO" && (
                <Deadline order={receipt.order} />
              )}
              <div className="payment-summary">
                <span>Medio elegido</span>
                <strong>
                  {receipt.provider === "TRANSFERENCIA"
                    ? "Transferencia"
                    : receipt.provider === "TARJETA"
                      ? "Tarjeta"
                      : "Yape"}
                </strong>
              </div>
              <p className="muted">
                Coordina el pago con {receipt.order.store.name}
                {receipt.order.store.phone
                  ? ` al ${receipt.order.store.phone}`
                  : ""}
                . Sigue el estado para verificar su confirmación.
              </p>
              <Notice>
                El stock se separará en tienda al confirmarse el pago. La
                creación del pedido todavía no reserva productos.
              </Notice>
              <OrderSummary order={receipt.order} />
              <Link
                className="button wide"
                href={`/seguimiento?code=${encodeURIComponent(receipt.order.order_code)}`}
              >
                Seguir mi pedido ahora
              </Link>
              <button
                className="button secondary wide"
                onClick={() => {
                  setReceipt(null);
                  setName("");
                  setPhone("");
                  setDoc("");
                  setNotes("");
                  setProvider("YAPE");
                  window.location.assign(`/tienda/${storeId}`);
                }}
              >
                Iniciar un nuevo pedido
              </button>
            </div>
          </section>
        ) : !basket.cart.length ? (
          <Empty title="Primero, tus favoritos">
            <p>Tu carrito de esta sucursal está vacío.</p>
            <Link className="button" href={`/tienda/${storeId}`}>
              Explorar productos
            </Link>
          </Empty>
        ) : (
          <>
            <div className="checkout-heading">
              <span className="eyebrow">UN PASO MÁS Y LISTO</span>
              <h1>Finaliza tu pedido</h1>
              <p>Déjanos tus datos para coordinar el pago y el recojo.</p>
            </div>
            <div className="checkout-grid">
              <form onSubmit={send} className="checkout-form">
                <h2>
                  <span className="number-circle">1</span> Tus datos
                </h2>
                <p className="muted">
                  Sin cuentas ni contraseñas. Solo lo necesario para tu pedido.
                </p>
                <fieldset disabled={locked || busy}>
                  <label>
                    Nombre completo <span>*</span>
                    <input
                      autoComplete="name"
                      required
                      maxLength={200}
                      value={name}
                      onChange={(e) => setName(e.target.value)}
                      placeholder="Como aparece en tu documento"
                    />
                  </label>
                  <div className="form-row">
                    <label>
                      Teléfono <span>*</span>
                      <input
                        type="tel"
                        autoComplete="tel"
                        required
                        maxLength={40}
                        value={phone}
                        onChange={(e) => setPhone(e.target.value)}
                        placeholder="Ej. 987 654 321"
                      />
                      <small>Entre 7 y 15 dígitos.</small>
                    </label>
                    <label>
                      Documento <small>(opcional)</small>
                      <input
                        maxLength={64}
                        value={doc}
                        onChange={(e) => setDoc(e.target.value)}
                        placeholder="DNI o documento"
                      />
                    </label>
                  </div>
                  <label>
                    Notas de recojo o entrega <small>(opcional)</small>
                    <textarea
                      rows={3}
                      maxLength={2000}
                      value={notes}
                      onChange={(e) => setNotes(e.target.value)}
                      placeholder="¿Hay algo que debamos saber?"
                    />
                  </label>
                  <h2>
                    <span className="number-circle">2</span> ¿Cómo prefieres
                    pagar?
                  </h2>
                  <div className="payment-options">
                    {(
                      [
                        ["YAPE", "Yape", Smartphone],
                        ["TARJETA", "Tarjeta", CreditCard],
                        ["TRANSFERENCIA", "Transferencia", Landmark],
                      ] as const
                    ).map(([value, label, Icon]) => (
                      <label
                        key={value}
                        className={provider === value ? "chosen" : ""}
                      >
                        <input
                          type="radio"
                          name="provider"
                          value={value}
                          checked={provider === value}
                          onChange={() => setProvider(value)}
                        />
                        <Icon size={23} />
                        <span>{label}</span>
                      </label>
                    ))}
                    <SelectionLine selected={provider} />
                  </div>
                </fieldset>
                <Notice>
                  <ShieldCheck size={22} />
                  <span>
                    Tu pedido quedará pendiente de pago. El stock se separa
                    automáticamente en tienda en el instante en que se confirme
                    tu pago.
                  </span>
                </Notice>
                {locked && (
                  <Notice>
                    Tu solicitud está guardada. El reintento conserva
                    exactamente los mismos datos y referencia.
                  </Notice>
                )}
                {(error || storageError || totalError) && (
                  <Notice error>{error || storageError || totalError}</Notice>
                )}
                <button
                  className="button wide submit-order"
                  aria-busy={busy}
                  disabled={busy || !ready || !!totalError}
                >
                  {busy
                    ? "Confirmando pedido…"
                    : locked
                      ? "Reintentar el mismo pedido"
                      : "Crear pedido pendiente de pago"}
                </button>
                <p className="small text-center">
                  Aquí no se realiza ningún cobro automático.
                </p>
              </form>
              <aside className="checkout-aside">
                <h2>
                  <ShoppingBag size={21} /> Tu pedido
                </h2>
                {basket.cart.map((item) => (
                  <div className="summary-line" key={item.product.product_id}>
                    <span>
                      <b>{item.quantity} ×</b> {item.product.name.toUpperCase()}
                      {item.product.brand && !item.product.brand_logo_url && (
                        <span className="product-brand">
                          {item.product.brand}
                        </span>
                      )}
                    </span>
                    <strong>
                      {totalError
                        ? "Importe fuera de límite"
                        : formatPEN(cartTotal([item]))}
                    </strong>
                  </div>
                ))}
                <div className="summary-total">
                  <span>Total a pagar</span>
                  <strong>
                    <AnimatedNumber value={total} money />
                  </strong>
                </div>
                <Link href={`/tienda/${storeId}`} className="text-link">
                  Revisar carrito
                </Link>
                <p className="small">
                  Los precios y la disponibilidad corresponden únicamente a esta
                  sucursal.
                </p>
              </aside>
            </div>
          </>
        )}
      </main>
      <Footer store={receipt?.order.store} />
    </>
  );
}
