import { z } from 'zod';
import { createHash, randomUUID, timingSafeEqual } from 'node:crypto';
import type pg from 'pg';
import { one, rows, scalar, transaction, type PoolClient } from '../db/index.js';
import { publicOrderSql } from '../db/web-sql.js';
import { write, permissions, type Actor } from './access.js';
import { Operation, audit, openPeriod, post } from './ledger.js';
import { movement } from './retail.js';
import { add, multiply, debit, credit } from '../domain/money.js';
import { uuid, optional, text, quantity, integer, digital, today } from '../utils/validation.js';
import { bad, conflict, missing, forbidden, ApiError } from '../utils/errors.js';
import { groupItems } from '../routes/operations.js';
const sha = (value: string | Buffer): Buffer => createHash('sha256').update(value).digest();
export const secureEqual = (a: string, b: string): boolean => timingSafeEqual(sha(a), sha(b));
export function phone(value: string): string {
  if (Buffer.byteLength(value) > 40 || !/^[0-9+ ().-]*$/.test(value)) throw bad('Teléfono inválido');
  const result = value.replace(/[^0-9]/g, '');
  if (result.length < 7 || result.length > 15) throw bad('Teléfono requiere 7..15 dígitos');
  return result;
}
export function orderCode(): string {
  const alphabet = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
  let value = BigInt('0x' + randomUUID().replaceAll('-', '')),
    code = '';
  for (let i = 0; i < 26; i++) {
    code = alphabet[Number(value & 31n)] + code;
    value >>= 5n;
  }
  return 'WEB-' + code;
}
const trimmedOptional = (max: number) =>
  optional(
    z
      .string()
      .transform((v) => v.trim())
      .pipe(text(max)),
  );
export const createOrderSchema = z
  .object({
    client_order_ref: trimmedOptional(80),
    customer_name: z
      .string()
      .transform((v) => v.trim())
      .pipe(text(200)),
    customer_phone: z.string().transform(phone),
    customer_doc: trimmedOptional(64),
    delivery_notes: trimmedOptional(2000),
    payment_provider: z.enum(['YAPE', 'TARJETA', 'TRANSFERENCIA']),
    items: z
      .array(z.object({ product_id: uuid, quantity }).strict())
      .min(1)
      .max(1000),
  })
  .strict();
export const publicView = (tx: PoolClient, id: string): Promise<Record<string, any>> =>
  scalar(tx, publicOrderSql, [id]);
export async function createOrder(
  pool: pg.Pool,
  store: string,
  ttl: number,
  raw: unknown,
): Promise<{ status: number; body: Record<string, any> }> {
  const input = createOrderSchema.parse(raw);
  input.items = groupItems(input.items);
  const hash = sha(JSON.stringify([store, input])).toString('hex');
  return write(pool, null, async (tx) => {
    // No stock reservation or product row locks at checkout. UUID reference serializes only its replay.
    if (input.client_order_ref) {
      const key = sha(`web-checkout:${store}:${input.client_order_ref}`).readBigInt64BE(0);
      await tx.query('SELECT pg_advisory_xact_lock($1)', [key.toString()]);
    }
    if (
      !(await scalar<boolean>(tx, 'SELECT EXISTS(SELECT 1 FROM stores WHERE id=$1 AND is_active)', [store]))
    )
      throw missing();
    if (input.client_order_ref) {
      const prior = (
        await rows(
          tx,
          'SELECT id,client_order_hash FROM web_orders WHERE store_id=$1 AND client_order_ref=$2',
          [store, input.client_order_ref],
        )
      )[0];
      if (prior) {
        if (prior.client_order_hash !== hash)
          throw conflict('client_order_ref ya está asociado a otro pedido');
        return { status: 200, body: await publicView(tx, prior.id) };
      }
    }
    const products = await rows(
      tx,
      'SELECT p.id,p.name,sp.sale_price_cents,sp.stock FROM store_products sp JOIN products p ON p.id=sp.product_id WHERE sp.store_id=$1 AND p.id=ANY($2) AND p.is_active AND sp.is_active AND sp.is_available_web ORDER BY p.id',
      [store, input.items.map((i) => i.product_id)],
    );
    if (products.length !== input.items.length)
      throw bad('Producto no disponible para compra web en esta tienda');
    let total = 0;
    for (const [index, product] of products.entries()) {
      const item = input.items[index]!;
      if (product.stock < item.quantity)
        throw conflict(`Stock informativo insuficiente para ${item.product_id}`);
      total = add(total, multiply(product.sale_price_cents, item.quantity));
    }
    const id = randomUUID();
    await tx.query(
      'INSERT INTO web_orders(id,order_code,store_id,customer_name,customer_phone,customer_doc,delivery_notes,payment_provider,total_cents,expires_at,client_order_ref,client_order_hash) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,now()+make_interval(mins=>$10),$11,$12)',
      [
        id,
        orderCode(),
        store,
        input.customer_name,
        input.customer_phone,
        input.customer_doc,
        input.delivery_notes,
        input.payment_provider,
        total,
        ttl,
        input.client_order_ref,
        input.client_order_ref ? hash : null,
      ],
    );
    for (const [index, product] of products.entries()) {
      const item = input.items[index]!;
      await tx.query(
        'INSERT INTO web_order_items(id,web_order_id,product_id,product_name_snapshot,quantity,unit_price_cents,subtotal_cents) VALUES($1,$2,$3,$4,$5,$6,$7)',
        [
          randomUUID(),
          id,
          item.product_id,
          product.name,
          item.quantity,
          product.sale_price_cents,
          multiply(product.sale_price_cents, item.quantity),
        ],
      );
    }
    return { status: 201, body: await publicView(tx, id) };
  });
}
export const confirmationSchema = z
  .object({
    order_id: optional(uuid),
    order_code: optional(text(30)),
    external_payment_ref: text(120).refine((v) => v === v.trim()),
    paid_amount_cents: optional(integer),
    payment_method: digital,
    payment_provider: optional(z.string()),
  })
  .strict();
export type Confirmation = z.infer<typeof confirmationSchema>;
export interface ManualOrigin {
  actor: Actor;
  store: string;
  operation_id: string;
}
class Rejection extends Error {
  constructor(
    readonly error: ApiError,
    readonly order: string,
    readonly store: string,
    readonly details: unknown,
    readonly expire = false,
  ) {
    super(error.message);
  }
}
export async function confirmPayment(
  pool: pg.Pool,
  input: Confirmation,
  manual: ManualOrigin | null,
): Promise<Record<string, any>> {
  if (!input.order_id && !input.order_code) throw bad('Se requiere order_id u order_code');
  if (!manual && (input.paid_amount_cents === null || input.payment_provider === null))
    throw bad('Webhook requiere importe y proveedor');
  try {
    return await write(pool, manual?.actor ?? null, async (tx) => {
      const identity = (
        await rows(
          tx,
          'SELECT id,store_id FROM web_orders WHERE ($1::uuid IS NULL OR id=$1) AND ($2::text IS NULL OR order_code=$2)',
          [input.order_id, input.order_code],
        )
      )[0];
      if (!identity || (manual && identity.store_id !== manual.store)) throw missing();
      const store = identity.store_id as string,
        active = await scalar<boolean>(tx, 'SELECT is_active FROM stores WHERE id=$1 FOR UPDATE', [store]);
      let op: Operation | null = null;
      if (manual) {
        const keys = await permissions(tx, manual.actor, store);
        if (!keys.has('pos.ver_pedidos_web') || !keys.has('pos.vender')) throw forbidden();
        op = new Operation(manual.operation_id, manual.actor.id, store, 'web_orders.confirm_payment', input);
        const replay = await op.replay(tx);
        if (replay) return replay;
      }
      const order = await one(
        tx,
        'SELECT id,store_id,status,total_cents,payment_provider,external_payment_ref,expires_at<=clock_timestamp() AS is_expired FROM web_orders WHERE id=$1 FOR UPDATE',
        [identity.id],
      );
      const reject = (
        code: string,
        status: number,
        message: string,
        details: unknown,
        expire = false,
      ): never => {
        throw new Rejection(new ApiError(status, code, message), order.id, store, details, expire);
      };
      const previous = (
        await rows(tx, 'SELECT id FROM web_orders WHERE external_payment_ref=$1', [
          input.external_payment_ref,
        ])
      )[0];
      if (previous) {
        if (previous.id !== order.id) throw conflict('external_payment_ref pertenece a otro pedido');
        const response = await publicView(tx, order.id);
        await op?.record(tx, response);
        return response;
      }
      if (
        ['CANCELADO', 'EXPIRADO'].includes(order.status) ||
        (order.status === 'PENDIENTE_PAGO' && order.is_expired)
      )
        reject(
          'PAGO_SOBRE_PEDIDO_EXPIRADO_O_CANCELADO',
          409,
          'Pago recibido sobre pedido expirado o cancelado; requiere conciliación',
          { external_payment_ref: input.external_payment_ref, status: order.status },
          order.status === 'PENDIENTE_PAGO' && order.is_expired,
        );
      if (
        order.external_payment_ref ||
        ['PAGADO_RESERVADO', 'LISTO_RECOJO', 'ENTREGADO'].includes(order.status)
      )
        throw conflict('Pedido ya pagado con otra referencia');
      const paid = input.paid_amount_cents ?? order.total_cents,
        provider = input.payment_provider ?? order.payment_provider,
        expected = order.payment_provider === 'YAPE' ? 'YAPE_PLIN' : order.payment_provider;
      if (paid !== order.total_cents)
        reject('MONTO_INCORRECTO_AL_CONFIRMAR_PAGO_WEB', 422, 'Importe pagado no coincide con el pedido', {
          paid_amount_cents: paid,
          expected_amount_cents: order.total_cents,
          external_payment_ref: input.external_payment_ref,
        });
      if (provider !== order.payment_provider || input.payment_method !== expected)
        reject(
          'PROVEEDOR_INCORRECTO_AL_CONFIRMAR_PAGO_WEB',
          422,
          'Proveedor o medio de pago no coincide con el pedido',
          { payment_provider: provider, payment_method: input.payment_method },
        );
      if (!active)
        reject(
          'TIENDA_INACTIVA_AL_CONFIRMAR_PAGO_WEB',
          409,
          'Tienda inactiva; el pago requiere conciliación',
          {},
        );
      await openPeriod(tx, store, today());
      const items = await rows(
        tx,
        'SELECT product_id,product_name_snapshot,quantity,unit_price_cents,subtotal_cents FROM web_order_items WHERE web_order_id=$1 ORDER BY product_id',
        [order.id],
      );
      if (!items.length) throw conflict('Pedido sin ítems');
      const locked = await rows(
          tx,
          'SELECT sp.product_id,p.sku,sp.stock,sp.average_cost_cents,(p.is_active AND sp.is_active) AS is_active,sp.is_available_web FROM store_products sp JOIN products p ON p.id=sp.product_id WHERE sp.store_id=$1 AND sp.product_id=ANY($2) ORDER BY sp.product_id FOR UPDATE OF sp',
          [store, items.map((i) => i.product_id)],
        ),
        byProduct = new Map(locked.map((st) => [st.product_id, st]));
      let total = 0,
        cost = 0;
      for (const item of items) {
        const st = byProduct.get(item.product_id);
        if (!st || !st.is_active || !st.is_available_web || st.stock < item.quantity)
          reject(
            'SIN_STOCK_AL_CONFIRMAR_PAGO_WEB',
            409,
            `Producto ${item.product_name_snapshot} (${item.product_id}): solicitado ${item.quantity}, disponible ${st?.stock ?? 0}; pago requiere conciliación`,
            {
              product_id: item.product_id,
              requested_quantity: item.quantity,
              available_stock: st?.stock ?? 0,
              external_payment_ref: input.external_payment_ref,
            },
          );
        cost = add(cost, multiply(st!.average_cost_cents, item.quantity));
        total = add(total, item.subtotal_cents);
      }
      if (total !== order.total_cents) throw conflict('Snapshots del pedido inconsistentes');
      const receipt = await one(
          tx,
          'UPDATE stores SET next_receipt_number=next_receipt_number+1 WHERE id=$1 RETURNING receipt_series,next_receipt_number-1 AS number',
          [store],
        ),
        sale = randomUUID(),
        operationId = manual?.operation_id ?? randomUUID(),
        hash = sha(
          JSON.stringify([order.id, input.external_payment_ref, paid, input.payment_method, provider]),
        ).toString('hex');
      await tx.query(
        "INSERT INTO sales(id,operation_id,operation_hash,store_id,user_id,cash_session_id,channel,payment_method,receipt_series,receipt_number,total_cents,total_cost_cents,cash_amount_cents) VALUES($1,$2,$3,$4,NULL,NULL,'WEB',$5,$6,$7,$8,$9,0)",
        [
          sale,
          operationId,
          hash,
          store,
          input.payment_method,
          receipt.receipt_series,
          receipt.number,
          total,
          cost,
        ],
      );
      for (const item of items) {
        const st = byProduct.get(item.product_id)!;
        await tx.query(
          'INSERT INTO sale_items(id,sale_id,product_id,product_sku_snapshot,product_name_snapshot,quantity,unit_price_cents,unit_cost_cents,subtotal_cents) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)',
          [
            randomUUID(),
            sale,
            item.product_id,
            st.sku,
            item.product_name_snapshot,
            item.quantity,
            item.unit_price_cents,
            st.average_cost_cents,
            item.subtotal_cents,
          ],
        );
        await movement(tx, {
          store,
          product: item.product_id,
          actor: manual?.actor.id ?? null,
          kind: 'VENTA_WEB',
          delta: -item.quantity,
          before: st.stock,
          cost: st.average_cost_cents,
          reference: sale,
          notes: 'Confirmación de pago web',
        });
      }
      await post(tx, {
        store,
        actor: manual?.actor.id ?? null,
        date: today(),
        source: 'VENTA',
        sourceId: sale,
        description: 'Venta web con pago confirmado',
        lines: [
          debit('104', 'Bancos / pasarela de pagos', total),
          credit('701', 'Ventas web', total),
          debit('691', 'Costo de ventas', cost),
          credit('201', 'Mercaderías', cost),
        ],
      });
      await tx.query(
        "UPDATE web_orders SET status='PAGADO_RESERVADO',external_payment_ref=$2,sale_id=$3,paid_at=now() WHERE id=$1",
        [order.id, input.external_payment_ref, sale],
      );
      await audit(tx, manual?.actor.id ?? null, store, 'PAGO_WEB_CONFIRMADO', 'web_orders', order.id, {
        external_payment_ref: input.external_payment_ref,
        sale_id: sale,
        paid_amount_cents: paid,
      });
      const response = await publicView(tx, order.id);
      await op?.record(tx, response);
      return response;
    });
  } catch (error) {
    if (!(error instanceof Rejection)) throw error;
    // Rollback has completed. A separate transaction persists only the reconciliation alert.
    await write(pool, manual?.actor ?? null, async (tx) => {
      if (error.expire) {
        await one(tx, 'SELECT id FROM stores WHERE id=$1 FOR UPDATE', [error.store]);
        await tx.query(
          "UPDATE web_orders SET status='EXPIRADO' WHERE id=$1 AND status='PENDIENTE_PAGO' AND expires_at<=clock_timestamp()",
          [error.order],
        );
      }
      await audit(
        tx,
        manual?.actor.id ?? null,
        error.store,
        error.error.code,
        'web_orders',
        error.order,
        error.details,
      );
    });
    throw error.error;
  }
}
export async function lookupOrder(
  pool: pg.Pool,
  code: string,
  supplied: unknown,
): Promise<Record<string, any>> {
  if (code.length > 30) throw missing();
  if (supplied === undefined) throw bad('Se requiere phone');
  let normalized: string;
  try {
    normalized = phone(z.string().parse(supplied));
  } catch {
    throw missing();
  }
  return transaction(
    pool,
    async (tx) => {
      const order = (
        await rows(tx, 'SELECT id,customer_phone FROM web_orders WHERE order_code=$1', [code])
      )[0];
      if (!order || !secureEqual(normalized, phone(order.customer_phone))) throw missing();
      return publicView(tx, order.id);
    },
    true,
  );
}
