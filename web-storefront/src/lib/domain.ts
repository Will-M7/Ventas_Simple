import { z } from "zod";
const cents = z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER);
export const storeSchema = z.object({
  id: z.string().uuid(),
  code: z.string(),
  name: z.string(),
  address: z.string().nullable(),
  phone: z.string().nullable(),
});
export const categorySchema = z.object({
  id: z.string().uuid(),
  name: z.string(),
});
export const productSchema = z.object({
  product_id: z.string().uuid(),
  sku: z.string(),
  barcode: z.string().nullable(),
  name: z.string().trim().toUpperCase(),
  brand: z.string().nullable().optional(),
  brand_name: z.string().nullish(),
  brand_logo_url: z.string().nullish(),
  description: z.string().nullable(),
  category_id: z.string().nullable(),
  category_name: z.string().nullable(),
  sale_price_cents: cents,
  available_stock: z.number().int().nonnegative(),
  in_stock: z.boolean(),
  has_image: z.boolean(),
  image_version: z.string().nullish(),
});
export const orderSchema = z.object({
  id: z.string(),
  order_code: z.string(),
  status: z.enum([
    "PENDIENTE_PAGO",
    "PAGADO_RESERVADO",
    "LISTO_RECOJO",
    "ENTREGADO",
    "EXPIRADO",
    "CANCELADO",
  ]),
  total_cents: cents,
  created_at: z.string(),
  expires_at: z.string(),
  paid_at: z.string().nullable(),
  store: storeSchema,
  items: z.array(
    z.object({
      product_id: z.string(),
      name: z.string(),
      quantity: z.number().int().positive(),
      unit_price_cents: cents,
      subtotal_cents: cents,
    }),
  ),
});
export type Store = z.infer<typeof storeSchema>;
export type Product = z.infer<typeof productSchema>;
export type Order = z.infer<typeof orderSchema>;
export type Provider = "YAPE" | "TARJETA" | "TRANSFERENCIA";
export type OrderBody = {
  client_order_ref: string;
  customer_name: string;
  customer_phone: string;
  customer_doc: string | null;
  delivery_notes: string | null;
  payment_provider: Provider;
  items: { product_id: string; quantity: number }[];
};
export type CartItem = { product: Product; quantity: number };
export type Receipt = { order: Order; phone: string; provider: Provider };
export function formatPEN(value: number): string {
  const n = integer(value);
  return `S/ ${n / 100n}.${(n % 100n).toString().padStart(2, "0")}`;
}
function integer(value: number): bigint {
  if (!Number.isSafeInteger(value) || value < 0)
    throw new Error("Importe inválido");
  return BigInt(value);
}
export function cartTotal(items: CartItem[]): number {
  const n = items.reduce(
    (s, i) => s + integer(i.product.sale_price_cents) * integer(i.quantity),
    0n,
  );
  if (n > BigInt(Number.MAX_SAFE_INTEGER))
    throw new Error("El total supera el límite permitido");
  return Number(n);
}
export function normalizePhone(value: string): string {
  const digits = value.replace(/\D/g, "");
  if (
    new TextEncoder().encode(value).length > 40 ||
    !/^[0-9+ ()\-.]+$/.test(value) ||
    digits.length < 7 ||
    digits.length > 15
  )
    throw new Error("Ingresa un teléfono de 7 a 15 dígitos.");
  return digits;
}
export function validateBody(body: OrderBody): void {
  normalizePhone(body.customer_phone);
  if (!body.customer_name.trim() || [...body.customer_name.trim()].length > 200)
    throw new Error("Ingresa tu nombre completo (máximo 200 caracteres).");
  if (
    (body.customer_doc && [...body.customer_doc].length > 64) ||
    (body.delivery_notes && [...body.delivery_notes].length > 2000)
  )
    throw new Error("Revisa la longitud del documento o las notas.");
  if (body.items.length > 1000)
    throw new Error("El pedido admite hasta 1000 productos distintos.");
  if (!body.items.length) throw new Error("Tu carrito está vacío.");
}
