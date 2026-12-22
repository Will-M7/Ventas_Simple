"use client";
import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import {
  ShoppingBag,
  Search,
  Plus,
  Check,
  Minus,
  X,
  Trash2,
  Package,
  MapPin,
} from "lucide-react";
import { api } from "@/lib/api";
import {
  cartTotal,
  formatPEN,
  type Product,
  type Store,
  type CartItem,
} from "@/lib/domain";
import { selectedStore } from "@/lib/storage";
import { useBasket } from "@/lib/use-basket";
import { AnimatedNumber, SelectionLine, useHeader, useReveal } from "./motion";
import { Brand, Footer, Notice, Loading, Empty } from "./ui";
export function ProductImage({ product }: { product: Product }) {
  const logo = api.logo(product.brand_logo_url);
  const [failedLogo, setFailedLogo] = useState<string | null>(null);
  const src = api.image(product.product_id, product.image_version);
  const [failedSrc, setFailedSrc] = useState<string | null>(null);
  return (
    <div className="product-image">
      {product.has_image && failedSrc !== src ? (
        /* Public images intentionally use the API origin, including LAN deployments. */ <img
          src={src}
          alt={product.name}
          loading="lazy"
          onError={() => setFailedSrc(src)}
        />
      ) : (
        <div className="product-placeholder">
          <Package size={45} strokeWidth={1} />
          <span>mayis</span>
        </div>
      )}
      {logo && failedLogo !== logo && (
        <img
          className="brand-logo"
          alt={product.brand_name || "Logo de marca"}
          src={logo}
          loading="lazy"
          onError={() => setFailedLogo(logo)}
        />
      )}
    </div>
  );
}
export function Catalog({ storeId }: { storeId: string }) {
  const { basket, ready, error: storageError, update } = useBasket(storeId);
  const [store, setStore] = useState<Store>();
  const [categories, setCategories] = useState<{ id: string; name: string }[]>(
    [],
  );
  const [products, setProducts] = useState<Product[]>([]);
  const [q, setQ] = useState("");
  const [query, setQuery] = useState("");
  const [category, setCategory] = useState("");
  const [offset, setOffset] = useState(0);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [toast, setToast] = useState("");
  const [attempt, setAttempt] = useState(0);
  const grid = useReveal<HTMLDivElement>(loading);
  const header = useHeader();
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const timer = setTimeout(() => {
      setQuery(q.trim());
      setOffset(0);
    }, 300);
    return () => clearTimeout(timer);
  }, [q]);
  useEffect(() => {
    const abort = new AbortController();
    api
      .stores(abort.signal)
      .then((data) => {
        const found = data.items.find((s) => s.id === storeId);
        if (!found)
          throw new Error(
            "Esta sucursal no está disponible. Elige otra tienda.",
          );
        setStore(found);
        try {
          selectedStore(storeId);
        } catch {
          /* basket displays error */
        }
      })
      .catch((e) => {
        if (!abort.signal.aborted) setError(e.message);
      });
    return () => abort.abort();
  }, [storeId, attempt]);
  useEffect(() => {
    const abort = new AbortController();
    setLoading(true);
    setError("");
    const params = new URLSearchParams({ limit: "12", offset: String(offset) });
    if (query) params.set("q", query);
    if (category) params.set("category_id", category);
    Promise.all([
      api.categories(storeId, abort.signal),
      api.products(storeId, params, abort.signal),
    ])
      .then(([cats, data]) => {
        setCategories(cats.items);
        setProducts(data.items);
        setTotal(data.total);
      })
      .catch((e) => {
        if (!abort.signal.aborted) setError(e.message);
      })
      .finally(() => {
        if (!abort.signal.aborted) setLoading(false);
      });
    return () => abort.abort();
  }, [storeId, query, category, offset, attempt]);
  useEffect(() => {
    if (!toast) return;
    const id = setTimeout(() => setToast(""), 3000);
    return () => clearTimeout(id);
  }, [toast]);
  const count = basket.cart.reduce((n, i) => n + i.quantity, 0);
  const locked = !!basket.pending;
  function add(product: Product, quantity: number) {
    try {
      update((current) => {
        if (current.pending)
          throw new Error(
            "Resuelve tu pedido pendiente antes de cambiar el carrito.",
          );
        const previous = current.cart.find(
          (i) => i.product.product_id === product.product_id,
        );
        const next = (previous?.quantity || 0) + quantity;
        if (next > product.available_stock)
          throw new Error(
            `Solo hay ${product.available_stock} unidades disponibles.`,
          );
        return {
          ...current,
          cart: [
            ...current.cart.filter(
              (i) => i.product.product_id !== product.product_id,
            ),
            { product, quantity: next },
          ],
        };
      });
      setToast(`${product.name} agregado al carrito`);
      return true;
    } catch (e) {
      setToast(e instanceof Error ? e.message : "No se pudo agregar.");
      return false;
    }
  }
  function adjust(item: CartItem, quantity: number) {
    try {
      update((current) => {
        if (current.pending)
          throw new Error("Hay un pedido pendiente de respuesta.");
        return {
          ...current,
          cart: current.cart.flatMap((i) =>
            i.product.product_id !== item.product.product_id
              ? [i]
              : quantity > 0
                ? [
                    {
                      ...i,
                      quantity: Math.min(quantity, i.product.available_stock),
                    },
                  ]
                : [],
          ),
        };
      });
    } catch (e) {
      setToast((e as Error).message);
    }
  }
  let sum = 0;
  let moneyError = "";
  try {
    sum = cartTotal(basket.cart);
  } catch (e) {
    moneyError = (e as Error).message;
  }
  return (
    <>
      <header className="catalog-header" ref={header}>
        <div className="container catalog-top">
          <Brand />
          <div className="active-store">
            <MapPin size={19} />
            <div>
              <strong>{store?.name || "Tu sucursal"}</strong>
              <Link href="/">Cambiar sucursal</Link>
            </div>
          </div>
          <Link className="text-link follow-link" href="/seguimiento">
            Seguir mi pedido
          </Link>
          <button
            className="button cart-button"
            aria-label={`Mi carrito, ${count} unidades`}
            onClick={() => dialog.current?.showModal()}
          >
            <ShoppingBag size={19} />
            <span>Mi carrito</span>
            <b>
              <AnimatedNumber value={count} />
            </b>
          </button>
        </div>
        <div className="container">
          <label className="search">
            <Search size={21} />
            <input
              aria-label="Buscar productos"
              placeholder="¿Qué necesitas hoy? Busca por nombre, categoría, marca o código"
              value={q}
              maxLength={200}
              onChange={(e) => setQ(limitSearch(e.target.value))}
            />
            {q && (
              <button
                className="icon-button"
                aria-label="Limpiar búsqueda"
                onClick={() => setQ("")}
              >
                <X size={18} />
              </button>
            )}
          </label>
          <nav className="categories" aria-label="Categorías">
            <button
              aria-pressed={!category}
              className={!category ? "selected" : ""}
              onClick={() => {
                setCategory("");
                setOffset(0);
              }}
            >
              Todos los productos
            </button>
            {categories.map((c) => (
              <button
                key={c.id}
                aria-pressed={category === c.id}
                className={category === c.id ? "selected" : ""}
                onClick={() => {
                  setCategory(c.id);
                  setOffset(0);
                }}
              >
                {c.name}
              </button>
            ))}
            <SelectionLine selected={category} />
          </nav>
        </div>
      </header>
      <main className="container catalog-main">
        <div className="catalog-banner">
          <div>
            <span className="eyebrow">TUS FAVORITOS, A MANO</span>
            <h1>
              Lo de todos los días.
              <br />
              <em>Así de cerca.</em>
            </h1>
            <p>Haz tu pedido y recógelo en {store?.name || "tu sucursal"}.</p>
          </div>
          <ShoppingBag size={106} strokeWidth={1} />
        </div>
        <div className="section-heading">
          <div>
            <h2>
              {query
                ? "Resultados de búsqueda"
                : categories.find((c) => c.id === category)?.name ||
                  "Explora tu tienda"}
            </h2>
            <p>
              <AnimatedNumber value={total} /> productos · Precios de esta
              sucursal
            </p>
          </div>
          <span className="availability-note">
            <span /> Stock actualizado al consultar
          </span>
        </div>
        {storageError && <Notice error>{storageError}</Notice>}
        {locked && (
          <Notice>
            Tu pedido espera una respuesta.{" "}
            <Link href={`/tienda/${storeId}/checkout`}>
              Continuar con el mismo pedido
            </Link>
          </Notice>
        )}
        {error ? (
          <Notice error>
            {error}{" "}
            <button
              className="text-link"
              onClick={() => setAttempt((x) => x + 1)}
            >
              Reintentar
            </button>
          </Notice>
        ) : loading ? (
          <Loading layout="product" />
        ) : products.length ? (
          <>
            <div className="product-grid" ref={grid}>
              {products.map((product) => (
                <ProductCard
                  key={`${product.product_id}:${product.available_stock}:${product.sale_price_cents}`}
                  product={product}
                  disabled={!ready || locked}
                  add={add}
                />
              ))}
            </div>
            <div className="pagination">
              <button
                className="button secondary"
                disabled={offset === 0}
                onClick={() => setOffset((n) => Math.max(0, n - 12))}
              >
                Anterior
              </button>
              <span>
                {offset + 1}–{Math.min(offset + 12, total)} de {total}
              </span>
              <button
                className="button secondary"
                disabled={offset + 12 >= total}
                onClick={() => setOffset((n) => n + 12)}
              >
                Siguiente
              </button>
            </div>
          </>
        ) : (
          <Empty title="No encontramos esos productos">
            <p>Prueba con otra búsqueda o categoría.</p>
            <button
              className="button secondary"
              onClick={() => {
                setQ("");
                setCategory("");
                setOffset(0);
              }}
            >
              Ver todos
            </button>
          </Empty>
        )}
      </main>
      <Footer store={store} />
      {toast && (
        <div className="toast" role="status">
          {toast}
        </div>
      )}
      <dialog
        ref={dialog}
        className="cart-dialog"
        onClick={(e) => {
          if (e.target === dialog.current) dialog.current?.close();
        }}
      >
        <div className="drawer-head">
          <div>
            <span className="eyebrow">{store?.name}</span>
            <h2>
              Tu carrito{" "}
              <span>
                (<AnimatedNumber value={count} />)
              </span>
            </h2>
          </div>
          <button
            className="icon-button"
            aria-label="Cerrar carrito"
            onClick={() => dialog.current?.close()}
          >
            <X />
          </button>
        </div>
        {basket.cart.length ? (
          <>
            <div className="cart-items">
              {basket.cart.map((item) => (
                <div className="cart-item" key={item.product.product_id}>
                  <ProductImage product={item.product} />
                  <div>
                    <h3>{item.product.name.toUpperCase()}</h3>
                    {item.product.brand && !item.product.brand_logo_url && (
                      <p className="product-brand">{item.product.brand}</p>
                    )}
                    <p>{formatPEN(item.product.sale_price_cents)} / unidad</p>
                    <div className="quantity">
                      <button
                        aria-label={`Quitar una unidad de ${item.product.name}`}
                        disabled={locked}
                        onClick={() => adjust(item, item.quantity - 1)}
                      >
                        <Minus size={15} />
                      </button>
                      <AnimatedNumber value={item.quantity} />
                      <button
                        aria-label={`Agregar una unidad de ${item.product.name}`}
                        disabled={
                          locked ||
                          item.quantity >= item.product.available_stock
                        }
                        onClick={() => adjust(item, item.quantity + 1)}
                      >
                        <Plus size={15} />
                      </button>
                    </div>
                  </div>
                  <button
                    className="icon-button"
                    aria-label={`Eliminar ${item.product.name}`}
                    disabled={locked}
                    onClick={() => adjust(item, 0)}
                  >
                    <Trash2 size={18} />
                  </button>
                </div>
              ))}
            </div>
            <div className="drawer-bottom">
              {moneyError ? (
                <Notice error>{moneyError}</Notice>
              ) : (
                <>
                  <div className="summary-total">
                    <span>Total</span>
                    <strong>
                      <AnimatedNumber value={sum} money />
                    </strong>
                  </div>
                  <p className="small">
                    La disponibilidad se verifica al crear el pedido. El stock
                    se separa al confirmar tu pago.
                  </p>
                  <Link
                    className="button wide"
                    href={`/tienda/${storeId}/checkout`}
                  >
                    {locked ? "Retomar pedido" : "Continuar con mi pedido"}
                  </Link>
                </>
              )}
            </div>
          </>
        ) : (
          <Empty title="Tu carrito espera tus favoritos">
            <p>Agrega productos para comenzar.</p>
          </Empty>
        )}
      </dialog>
    </>
  );
}
function ProductCard({
  product,
  disabled,
  add,
}: {
  product: Product;
  disabled: boolean;
  add: (product: Product, quantity: number) => boolean;
}) {
  const [added, setAdded] = useState(false);
  useEffect(() => {
    if (!added) return;
    const timer = setTimeout(() => setAdded(false), 1200);
    return () => clearTimeout(timer);
  }, [added]);
  const [quantity, setQuantity] = useState(1);
  const available = product.in_stock && product.available_stock > 0;
  return (
    <article className="product-card">
      <ProductImage product={product} />
      <div className="product-details">
        <h3>{product.name.toUpperCase()}</h3>
        <p className="sku">SKU {product.sku}</p>
        <strong className="price">{formatPEN(product.sale_price_cents)}</strong>
        <span className={`stock ${!available ? "sold-out" : ""}`}>
          {available
            ? `${product.available_stock} unidades disponibles`
            : "Sin stock por ahora"}
        </span>
        <div className="product-actions">
          <div className="quantity">
            <button
              aria-label={`Reducir cantidad de ${product.name}`}
              disabled={!available || quantity <= 1}
              onClick={() => setQuantity((q) => q - 1)}
            >
              <Minus size={14} />
            </button>
            <span>{quantity}</span>
            <button
              aria-label={`Aumentar cantidad de ${product.name}`}
              disabled={!available || quantity >= product.available_stock}
              onClick={() => setQuantity((q) => q + 1)}
            >
              <Plus size={14} />
            </button>
          </div>
          <button
            className="button"
            disabled={disabled || !available}
            aria-label={available ? "Agregar" : "Agotado"}
            onClick={() => setAdded(add(product, quantity))}
          >
            {available ? (
              <>
                {added ? (
                  <Check className="done" size={16} />
                ) : (
                  <Plus size={16} />
                )}{" "}
                {added ? "Agregado" : "Agregar"}
              </>
            ) : (
              "Agotado"
            )}
          </button>
        </div>
      </div>
    </article>
  );
}

function limitSearch(value: string): string {
  let result = "";
  for (const char of value) {
    if (new TextEncoder().encode(result + char).length > 200) break;
    result += char;
  }
  return result;
}
