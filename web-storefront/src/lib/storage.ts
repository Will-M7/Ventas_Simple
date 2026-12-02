import { API_BASE } from "./api";
import {
  productSchema,
  orderSchema,
  type CartItem,
  type OrderBody,
  type Receipt,
} from "./domain";
import { z } from "zod";
const bodySchema = z.object({
  client_order_ref: z.string().uuid(),
  customer_name: z.string(),
  customer_phone: z.string(),
  customer_doc: z.string().nullable(),
  delivery_notes: z.string().nullable(),
  payment_provider: z.enum(["YAPE", "TARJETA", "TRANSFERENCIA"]),
  items: z.array(
    z.object({
      product_id: z.string().uuid(),
      quantity: z.number().int().positive(),
    }),
  ),
});
const receiptSchema = z.object({
  order: orderSchema,
  phone: z.string(),
  provider: z.enum(["YAPE", "TARJETA", "TRANSFERENCIA"]),
});
const envelope = z.object({
  version: z.literal(1),
  cart: z.array(
    z.object({ product: productSchema, quantity: z.number().int().positive() }),
  ),
  ref: z.string().uuid().nullable(),
  pending: bodySchema.nullable(),
  receipts: z.array(receiptSchema),
});
export type Basket = {
  version: 1;
  cart: CartItem[];
  ref: string | null;
  pending: OrderBody | null;
  receipts: Receipt[];
};
export const emptyBasket = (): Basket => ({
  version: 1,
  cart: [],
  ref: null,
  pending: null,
  receipts: [],
});
export const key = (storeId: string) => `cerca:${API_BASE}:store:${storeId}`;
export function readBasket(id: string): Basket {
  const raw = localStorage.getItem(key(id));
  if (!raw) return emptyBasket();
  const result = envelope.safeParse(JSON.parse(raw));
  if (!result.success)
    throw new Error(
      "No pudimos leer tu carrito guardado. No se enviará un pedido hasta recuperar los datos.",
    );
  return result.data;
}
export function writeBasket(id: string, value: Basket): void {
  localStorage.setItem(key(id), JSON.stringify(value));
  window.dispatchEvent(new Event("cerca-change"));
}
export function selectedStore(id?: string): string | null {
  const name = `cerca:${API_BASE}:selected`;
  if (id) localStorage.setItem(name, id);
  return localStorage.getItem(name);
}
export function recentReceipts(): Receipt[] {
  const result: Receipt[] = [];
  for (let i = 0; i < localStorage.length; i++) {
    const name = localStorage.key(i);
    if (name?.startsWith(`cerca:${API_BASE}:store:`)) {
      try {
        result.push(
          ...readBasket(name.slice(name.lastIndexOf(":") + 1)).receipts,
        );
      } catch {
        /* Ignore unrelated damaged carts; opening that cart reports the problem. */
      }
    }
  }
  return result
    .sort(
      (a, b) => Date.parse(b.order.created_at) - Date.parse(a.order.created_at),
    )
    .slice(0, 10);
}
