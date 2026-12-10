"use client";
import Link from "next/link";
import { useEffect, useState } from "react";
import { MapPin, Phone, Store as StoreIcon, Check } from "lucide-react";
import { api } from "@/lib/api";
import { selectedStore } from "@/lib/storage";
import type { Store } from "@/lib/domain";
import { BagArt, Header, Footer, Loading, Notice, Empty } from "./ui";
export function StoreSelector() {
  const [stores, setStores] = useState<Store[]>([]);
  const [saved, setSaved] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const abort = new AbortController();
    setLoading(true);
    setError("");
    api
      .stores(abort.signal)
      .then((data) => {
        setStores(data.items);
        try {
          setSaved(selectedStore());
        } catch {
          /* browsing works without storage */
        }
      })
      .catch((e) => {
        if (!abort.signal.aborted) setError(e.message);
      })
      .finally(() => {
        if (!abort.signal.aborted) setLoading(false);
      });
    return () => abort.abort();
  }, [attempt]);
  const previous = stores.find((s) => s.id === saved);
  return (
    <>
      <Header />
      <main>
        <section className="container hero">
          <div>
            <span className="eyebrow">
              <span /> COMPRA LOCAL, COMPRA CERCA
            </span>
            <h1>
              Todo lo que necesitas.
              <br />
              <em>A un paso de ti.</em>
            </h1>
            <p className="hero-copy">
              Elige tu sucursal, encuentra tus favoritos y deja tu pedido listo
              para recoger.
            </p>
            <div className="hero-perks">
              <span>
                <Check size={16} /> Sin crear una cuenta
              </span>
              <span>
                <MapPin size={16} /> Recojo en tienda
              </span>
            </div>
          </div>
          <BagArt />
        </section>
        <section className="stores-section">
          <div className="container">
            <div className="section-heading">
              <div>
                <span className="eyebrow">EMPECEMOS POR AQUÍ</span>
                <h2>¿En qué sucursal comprarás?</h2>
                <p>Consulta los productos, precios y stock de tu tienda.</p>
              </div>
              <span className="step-pill">01 / Elige tu tienda</span>
            </div>
            {previous && (
              <div className="continue-card">
                <div>
                  <span className="small">TU ÚLTIMA SUCURSAL</span>
                  <h3>{previous.name}</h3>
                  <p>{previous.address || previous.code}</p>
                </div>
                <Link className="button" href={`/tienda/${previous.id}`}>
                  Continuar aquí
                </Link>
              </div>
            )}
            {loading ? (
              <Loading />
            ) : error ? (
              <Notice error>
                {error}{" "}
                <button
                  className="text-link"
                  onClick={() => setAttempt((a) => a + 1)}
                >
                  Reintentar
                </button>
              </Notice>
            ) : !stores.length ? (
              <Empty title="Pronto estaremos cerca">
                <p>No hay sucursales disponibles en este momento.</p>
              </Empty>
            ) : (
              <div className="store-grid">
                {stores.map((store, index) => (
                  <Link
                    key={store.id}
                    href={`/tienda/${store.id}`}
                    className="store-card"
                    onClick={() => {
                      try {
                        selectedStore(store.id);
                      } catch {
                        /* destination reports storage issue */
                      }
                    }}
                  >
                    <div className="flex justify-between items-center">
                      <span className="store-icon">
                        <StoreIcon size={26} />
                      </span>
                      <span className="store-number">
                        {String(index + 1).padStart(2, "0")}
                      </span>
                    </div>
                    <h3>{store.name}</h3>
                    <span className="store-code">{store.code}</span>
                    <p>
                      <MapPin size={17} />
                      {store.address || "Consulta la dirección con la sucursal"}
                    </p>
                    <p>
                      <Phone size={17} />
                      {store.phone || "Teléfono no disponible"}
                    </p>
                    <div className="store-card-bottom">
                      Comprar en esta sucursal <span>Elegir</span>
                    </div>
                  </Link>
                ))}
              </div>
            )}
            <div className="store-note">
              <ShoppingNote /> Cada sucursal tiene su propio carrito. Tus
              productos te esperan cuando vuelvas.
            </div>
          </div>
        </section>
        <section className="container how-grid">
          {[
            [
              "01",
              "Elige cerca",
              "Encuentra tu sucursal y explora su catálogo.",
            ],
            [
              "02",
              "Arma tu pedido",
              "Agrega tus productos y elige cómo pagar.",
            ],
            [
              "03",
              "Recoge y disfruta",
              "Sigue tu pedido y acércate cuando esté listo.",
            ],
          ].map(([n, title, text]) => (
            <div key={n}>
              <span>{n}</span>
              <h3>{title}</h3>
              <p>{text}</p>
            </div>
          ))}
        </section>
      </main>
      <Footer store={previous} />
    </>
  );
}
function ShoppingNote() {
  return <StoreIcon size={18} />;
}
