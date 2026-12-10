import { z } from "zod";
import {
  categorySchema,
  orderSchema,
  productSchema,
  storeSchema,
  type OrderBody,
} from "./domain";
const configured =
  process.env.NEXT_PUBLIC_API_BASE_URL || "http://127.0.0.1:3001";
const url = new URL(configured);
if (
  !["http:", "https:"].includes(url.protocol) ||
  url.username ||
  url.password ||
  url.pathname !== "/" ||
  url.search ||
  url.hash
)
  throw new Error("La URL de API debe ser un origen HTTP válido.");
export const API_BASE = url.origin;
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
async function request<T>(
  path: string,
  schema: z.ZodType<T>,
  body?: OrderBody,
  signal?: AbortSignal,
): Promise<T> {
  const timeout = AbortSignal.timeout(20000);
  const requestSignal = signal ? AbortSignal.any([signal, timeout]) : timeout;
  const response = await fetch(`${API_BASE}/api/public/v1/${path}`, {
    method: body ? "POST" : "GET",
    credentials: "omit",
    cache: "no-store",
    signal: requestSignal,
    headers: body ? { "Content-Type": "application/json" } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  const json: unknown = await response.json().catch(() => null);
  if (!response.ok) {
    const error = z
      .object({ error: z.object({ message: z.string() }) })
      .safeParse(json);
    throw new ApiError(
      response.status,
      response.status === 429
        ? "Demasiadas consultas. Espera un minuto y vuelve a intentar."
        : error.success
          ? error.data.error.message
          : "No pudimos completar la solicitud. Intenta nuevamente.",
    );
  }
  const parsed = schema.safeParse(json);
  if (!parsed.success)
    throw new Error(
      "La tienda respondió con datos inesperados. Vuelve a intentar.",
    );
  return parsed.data;
}
const segment = (v: string) => encodeURIComponent(v);
export const api = {
  stores: (signal?: AbortSignal) =>
    request(
      "stores",
      z.object({ items: z.array(storeSchema) }),
      undefined,
      signal,
    ),
  categories: (id: string, signal?: AbortSignal) =>
    request(
      `stores/${segment(id)}/categories`,
      z.object({ items: z.array(categorySchema) }),
      undefined,
      signal,
    ),
  products: (id: string, query: URLSearchParams, signal?: AbortSignal) =>
    request(
      `stores/${segment(id)}/products?${query}`,
      z.object({
        items: z.array(productSchema),
        total: z.number().int().nonnegative(),
        limit: z.number().int(),
        offset: z.number().int(),
      }),
      undefined,
      signal,
    ),
  createOrder: async (id: string, body: OrderBody) => {
    const order = await request(
      `stores/${segment(id)}/orders`,
      orderSchema,
      body,
    );
    if (order.store.id !== id)
      throw new Error(
        "La respuesta no corresponde a la sucursal seleccionada. Conservamos tu pedido para comprobarlo sin duplicarlo.",
      );
    return order;
  },
  order: (code: string, phone: string) =>
    request(
      `orders/${segment(code)}?${new URLSearchParams({ phone })}`,
      orderSchema,
    ),
  image: (id: string) =>
    `${API_BASE}/api/public/v1/products/${segment(id)}/image`,
};
