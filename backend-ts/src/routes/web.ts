import { productSearch } from '../services/product-search.js';
import express, { type Router, type RequestHandler } from 'express';
import { z } from 'zod';
import { type Context, scope, scoped } from './context.js';
import { requirePermission, ensureStore, write } from '../services/access.js';
import {
  createOrder,
  confirmPayment,
  confirmationSchema,
  lookupOrder,
  secureEqual,
} from '../services/web-orders.js';
import { scalar, jsonRows, one, rows, type PoolClient } from '../db/index.js';
import { audit } from '../services/ledger.js';
import { readImage } from '../services/images.js';
import { uuid, text, digital, page, paged } from '../utils/validation.js';
import { bad, conflict, unauthorized } from '../utils/errors.js';
export const states = [
  'PENDIENTE_PAGO',
  'PAGADO_RESERVADO',
  'LISTO_RECOJO',
  'ENTREGADO',
  'EXPIRADO',
  'CANCELADO',
] as const;
const internalProjection =
  "(to_jsonb(w)-'client_order_hash')||jsonb_build_object('items',(SELECT COALESCE(jsonb_agg(to_jsonb(i) ORDER BY i.product_id),'[]'::jsonb) FROM web_order_items i WHERE i.web_order_id=w.id))";
const internalView = (tx: PoolClient, store: string, id: string) =>
  scalar(tx, 'SELECT ' + internalProjection + ' FROM web_orders w WHERE id=$1 AND store_id=$2', [id, store]);
export const webhookAuth =
  (c: Context): RequestHandler =>
  (req, _res, next) => {
    const count = req.rawHeaders
      .filter((_, i) => i % 2 === 0)
      .filter((name) => name.toLowerCase() === 'x-webhook-secret').length;
    const secret = req.get('X-Webhook-Secret');
    if (count !== 1 || !secret || !secureEqual(secret, c.config.PAYMENT_WEBHOOK_SECRET)) throw unauthorized();
    next();
  };
export function publicRoutes(r: Router, c: Context, json: RequestHandler): void {
  r.get('/stores', async (_req, res) => {
    res.json({
      items: await jsonRows(
        c.pool,
        "SELECT jsonb_build_object('id',id,'code',code,'name',name,'address',address,'phone',phone) FROM stores WHERE is_active ORDER BY name,code,id",
      ),
    });
  });
  r.get('/stores/:store_id/categories', async (req, res) => {
    const store = uuid.parse(req.params.store_id);
    await ensureStore(c.pool, store);
    res.json({
      items: await jsonRows(
        c.pool,
        "SELECT jsonb_build_object('id',c.id,'name',c.name) FROM categories c WHERE c.is_active AND EXISTS(SELECT 1 FROM products p JOIN store_products sp ON sp.product_id=p.id WHERE p.category_id=c.id AND p.is_active AND sp.store_id=$1 AND sp.is_active AND sp.is_available_web) ORDER BY c.name,c.id",
        [store],
      ),
    });
  });
  r.get('/stores/:store_id/products', async (req, res) => {
    const store = uuid.parse(req.params.store_id);
    await ensureStore(c.pool, store);
    const p = page(req.query),
      args = [store, p.q === undefined ? null : `%${p.q}%`, p.category_id ?? null],
      where =
        'sp.store_id=$1 AND p.is_active AND sp.is_active AND sp.is_available_web AND ' +
        productSearch('$2') +
        ' AND ($3::uuid IS NULL OR p.category_id=$3)',
      total = await scalar<number>(
        c.pool,
        'SELECT count(*) FROM catalog_products p JOIN store_products sp ON sp.product_id=p.id WHERE ' + where,
        args,
      );
    const items = await jsonRows(
      c.pool,
      "SELECT jsonb_build_object('product_id',p.id,'sku',p.sku,'barcode',p.barcode,'name',p.name,'description',p.description,'brand',p.brand_name,'brand_name',p.brand_name,'brand_logo_url',p.brand_logo_url,'category_id',p.category_id,'category_name',p.category_name,'sale_price_cents',sp.sale_price_cents,'available_stock',GREATEST(sp.stock,0),'in_stock',sp.stock>0,'has_image',p.image_path IS NOT NULL,'image_version',md5(p.image_path)) FROM catalog_products p JOIN store_products sp ON sp.product_id=p.id WHERE " +
        where +
        ' ORDER BY p.name,p.id LIMIT $4 OFFSET $5',
      [...args, p.limit, p.offset],
    );
    res.json(paged(items, total, p));
  });
  r.get('/products/:product_id/image', async (req, res) => {
    const id = uuid.parse(req.params.product_id),
      path = await scalar<string | null>(
        c.pool,
        'SELECT p.image_path FROM products p WHERE p.id=$1 AND p.is_active AND EXISTS(SELECT 1 FROM store_products sp JOIN stores s ON s.id=sp.store_id WHERE sp.product_id=p.id AND sp.is_active AND sp.is_available_web AND s.is_active)',
        [id],
      );
    res
      .set('Cache-Control', 'no-store')
      .set('Cross-Origin-Resource-Policy', 'cross-origin')
      .type('png')
      .send(await readImage(c.config, path));
  });
  r.post('/stores/:store_id/orders', json, async (req, res) => {
    const result = await createOrder(
      c.pool,
      uuid.parse(req.params.store_id),
      c.config.WEB_ORDER_TTL_MINUTES,
      req.body,
    );
    res.status(result.status).json(result.body);
  });
  r.get('/orders/:order_code', async (req, res) => {
    res
      .set('Cache-Control', 'no-store')
      .json(await lookupOrder(c.pool, String(req.params.order_code), req.query.phone));
  });
  r.post('/webhooks/payment-confirmed', webhookAuth(c), json, async (req, res) => {
    const input = confirmationSchema
      .required({ paid_amount_cents: true, payment_provider: true })
      .parse(req.body);
    res.json(await confirmPayment(c.pool, input, null));
  });
}
export function internalWebRoutes(r: Router, c: Context): void {
  const sc = scoped(c),
    base = '/stores/:store_id/web-orders';
  r.get(base, sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'pos.ver_pedidos_web');
    const p = page(req.query);
    if (p.status && !states.includes(p.status as (typeof states)[number]))
      throw bad('Estado de pedido inválido');
    const args = [s.store, p.status ?? null, p.q === undefined ? null : `%${p.q}%`],
      where =
        'store_id=$1 AND ($2::text IS NULL OR status=$2) AND ($3::text IS NULL OR order_code ILIKE $3 OR customer_name ILIKE $3 OR customer_phone ILIKE $3)',
      total = await scalar<number>(c.pool, 'SELECT count(*) FROM web_orders WHERE ' + where, args);
    res.json(
      paged(
        await jsonRows(
          c.pool,
          'SELECT ' +
            internalProjection +
            ' FROM web_orders w WHERE ' +
            where +
            ' ORDER BY created_at DESC,id DESC LIMIT $4 OFFSET $5',
          [...args, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post(base + '/:order_id/confirm-payment', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'pos.ver_pedidos_web');
    requirePermission(s, 'pos.vender');
    const input = z
        .object({ operation_id: uuid, external_payment_ref: text(120), payment_method: digital })
        .strict()
        .parse(req.body),
      confirmation = confirmationSchema.parse({
        order_id: uuid.parse(req.params.order_id),
        external_payment_ref: input.external_payment_ref,
        payment_method: input.payment_method,
      });
    res.json(
      await confirmPayment(c.pool, confirmation, {
        actor: s.actor,
        store: s.store!,
        operation_id: input.operation_id,
      }),
    );
  });
  r.post(base + '/:order_id/status', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.order_id),
      input = z
        .object({ status: z.enum(states) })
        .strict()
        .parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const old = await one(
            tx,
            'SELECT status,sale_id FROM web_orders WHERE id=$1 AND store_id=$2 FOR UPDATE',
            [id, s.store],
          );
          if (old.status === input.status) return internalView(tx, s.store!, id);
          if (input.status === 'CANCELADO' && old.sale_id)
            throw conflict(
              `Pedido pagado: debe anular la venta vinculada vía /api/v2/stores/${s.store}/sales/${old.sale_id}/void`,
            );
          if (
            ![
              ['PAGADO_RESERVADO', 'LISTO_RECOJO'],
              ['LISTO_RECOJO', 'ENTREGADO'],
              ['PENDIENTE_PAGO', 'CANCELADO'],
            ].some(([from, to]) => old.status === from && input.status === to)
          )
            throw conflict('Transición operativa de pedido inválida');
          // Payment already posted the sale and reserved stock. Delivery must never debit it again.
          if (input.status === 'ENTREGADO') {
            const fulfilled = await scalar<boolean>(
              tx,
              `SELECT EXISTS (
              SELECT 1 FROM sales s
              JOIN web_orders o ON o.sale_id=s.id AND o.store_id=s.store_id
              WHERE o.id=$1 AND o.store_id=$2 AND s.channel='WEB' AND s.status='COMPLETADA'
                AND o.total_cents=s.total_cents
                AND EXISTS (SELECT 1 FROM web_order_items i WHERE i.web_order_id=o.id)
                AND NOT EXISTS (
                  SELECT 1 FROM web_order_items i
                  WHERE i.web_order_id=o.id AND NOT EXISTS (
                    SELECT 1 FROM inventory_movements m
                    WHERE m.store_id=o.store_id AND m.reference_id=s.id AND m.product_id=i.product_id
                      AND m.movement_type='VENTA_WEB' AND m.quantity_delta=-i.quantity
                  )
                )
            )`,
              [id, s.store],
            );
            if (!fulfilled)
              throw conflict('No se pudo verificar la venta y la salida de inventario de esta sucursal');
          }
          await tx.query('UPDATE web_orders SET status=$3 WHERE id=$1 AND store_id=$2', [
            id,
            s.store,
            input.status,
          ]);
          await audit(tx, s.actor.id, s.store, 'web_orders.status', 'web_orders', id, {
            from: old.status,
            to: input.status,
          });
          return internalView(tx, s.store!, id);
        },
        s,
        'pos.ver_pedidos_web',
      ),
    );
  });
  r.post(base + '/expire-stale', sc, async (req, res) => {
    const s = scope(req);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const ids = (
            await rows(
              tx,
              "SELECT id FROM web_orders WHERE store_id=$1 AND status='PENDIENTE_PAGO' AND expires_at<clock_timestamp() ORDER BY id FOR UPDATE",
              [s.store],
            )
          ).map((row) => row.id as string);
          await tx.query("UPDATE web_orders SET status='EXPIRADO' WHERE id=ANY($1::uuid[])", [ids]);
          for (const id of ids) await audit(tx, s.actor.id, s.store, 'web_orders.expire', 'web_orders', id);
          return { expired_count: ids.length };
        },
        s,
        'pos.ver_pedidos_web',
      ),
    );
  });
}
