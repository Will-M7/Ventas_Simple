"use client";
import { useCallback, useEffect, useState } from "react";
import { emptyBasket, readBasket, writeBasket, type Basket } from "./storage";
export function useBasket(id: string) {
  const [basket, setBasket] = useState<Basket>(emptyBasket);
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");
  const refresh = useCallback(() => {
    try {
      setBasket(readBasket(id));
      setError("");
      setReady(true);
    } catch {
      setError(
        "No se pudo acceder al carrito guardado. Habilita el almacenamiento del navegador para continuar.",
      );
      setReady(false);
    }
  }, [id]);
  useEffect(() => {
    refresh();
    window.addEventListener("storage", refresh);
    window.addEventListener("cerca-change", refresh);
    return () => {
      window.removeEventListener("storage", refresh);
      window.removeEventListener("cerca-change", refresh);
    };
  }, [refresh]);
  const update = useCallback(
    (transform: (current: Basket) => Basket) => {
      try {
        const next = transform(readBasket(id));
        writeBasket(id, next);
        setBasket(next);
        setError("");
        return next;
      } catch (e) {
        setError(
          e instanceof Error ? e.message : "No pudimos guardar el carrito.",
        );
        throw e;
      }
    },
    [id],
  );
  return { basket, ready, error, update };
}
