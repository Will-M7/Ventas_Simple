import type { Router } from 'express';
import { z } from 'zod';
import { randomUUID } from 'node:crypto';
import { type Context, scoped, scope } from './context.js';
import { write, requirePermission, can } from '../services/access.js';
import { Operation, audit, post, openPeriod } from '../services/ledger.js';
import {
  stocks,
  movement,
  cash,
  cashOpen,
  cashOwner,
  cashExpected,
  activateProduct,
} from '../services/retail.js';
import { one, rows, scalar, jsonRows, type DB } from '../db/index.js';
import { add, multiply, weightedAverage, cashComponent, debit, credit, stockSum } from '../domain/money.js';
import {
  uuid,
  quantity,
  signedQuantity,
  cents,
  integer,
  payment,
  optional,
  text,
  page,
  dates,
  paged,
  today,
} from '../utils/validation.js';
import { requireLinkedOrSetup } from '../services/initial-setup.js';
import { bad, conflict, forbidden } from '../utils/errors.js';
const item = z.object({ product_id: uuid, quantity }).strict();
const customerText = (max: number) =>
  optional(z.string().trim().max(max)).transform((value) => value || null);
const saleSchema = z
  .object({
    operation_id: uuid,
    payment_method: payment,
    cash_session_id: optional(uuid),
    cash_amount_cents: optional(integer),
    items: z.array(item).min(1).max(1000),
    customer_type: z.enum(['RAPIDA', 'PERSONA', 'EMPRESA']).default('RAPIDA'),
    customer_name: customerText(200),
    customer_doc: customerText(64),
    customer_address: customerText(500),
  })
  .strict();
const quickCustomer = {
  customer_type: 'RAPIDA',
  customer_name: null,
  customer_doc: null,
  customer_address: null,
} as const;
const saleProjection = `(to_jsonb(s)-'posting_txid'-'operation_hash') ||
  jsonb_build_object(
    'store',(SELECT jsonb_build_object('id',st.id,'name',st.name,'code',st.code,'address',st.address,'phone',st.phone) FROM stores st WHERE st.id=s.store_id),
    'cashier',(SELECT jsonb_build_object('id',u.id,'full_name',u.full_name,'username',u.username) FROM users u WHERE u.id=s.user_id),
    'payment_breakdown',CASE WHEN s.payment_method='MIXTO' THEN
      jsonb_build_array(jsonb_build_object('method','EFECTIVO','amount_cents',s.cash_amount_cents),
                        jsonb_build_object('method','DIGITAL','amount_cents',s.total_cents-s.cash_amount_cents))
      ELSE jsonb_build_array(jsonb_build_object('method',s.payment_method,'amount_cents',s.total_cents)) END,
    'items',COALESCE(
    (SELECT jsonb_agg(to_jsonb(i) ORDER BY i.product_id) FROM sale_items i WHERE i.sale_id=s.id),
    '[]'::jsonb
  ))`;
export const purchaseSchema = z
  .object({
    operation_id: uuid,
    items: z
      .array(z.object({ product_id: uuid, quantity, unit_cost_cents: cents }).strict())
      .min(1)
      .max(1000),
    notes: optional(z.string()),
  })
  .strict();
export function groupItems<T extends { product_id: string; quantity: number; unit_cost_cents?: number }>(
  items: T[],
): T[] {
  const grouped = new Map<string, T>();
  for (const item of items) {
    const prior = grouped.get(item.product_id);
    if (prior) {
      if (prior.unit_cost_cents !== item.unit_cost_cents)
        throw bad('Un producto repetido debe tener el mismo costo');
      prior.quantity = stockSum(prior.quantity, item.quantity);
    } else grouped.set(item.product_id, { ...item });
  }
  return [...grouped.values()].sort((a, b) => a.product_id.localeCompare(b.product_id));
}
export const saleView = (
  db: DB,
  store: string,
  id: string,
  seller: string | null = null,
): Promise<Record<string, any>> =>
  scalar(
    db,
    `SELECT ${saleProjection} FROM sales s WHERE s.id=$1 AND s.store_id=$2 AND ($3::uuid IS NULL OR s.user_id=$3)`,
    [id, store, seller],
  );
function requireSalesHistory(s: ReturnType<typeof scope>): void {
  if (
    s.actor.system_role === 'SUPER_ADMIN' ||
    !['pos.vender', 'pos.anular_venta', 'dashboard.operativo_tienda', 'dashboard.finanzas_tienda'].some((p) =>
      can(s, p),
    )
  )
    throw forbidden();
}
export function operationRoutes(r: Router, c: Context): void {
  const sc = scoped(c);
  const base = '/stores/:store_id';
  r.post(base + '/inventory/purchases', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!;
    const input = purchaseSchema.parse(req.body);
    input.items = groupItems(input.items);
    const op = new Operation(input.operation_id, s.actor.id, store, 'inventory.purchase', input);
    const result = await write(
      c.pool,
      s.actor,
      async (tx) => {
        const replay = await op.replay(tx);
        if (replay) return { status: 200, body: replay };
        await openPeriod(tx, store, today());
        const locked = await stocks(
          tx,
          store,
          input.items.map((i) => i.product_id),
        );
        let total = 0;
        const movements = [];
        for (const [index, st] of locked.entries()) {
          const item = input.items[index]!;
          const average = weightedAverage(
            st.stock,
            st.average_cost_cents,
            item.quantity,
            item.unit_cost_cents,
          );
          total = add(total, multiply(item.unit_cost_cents, item.quantity));
          await tx.query(
            'UPDATE store_products SET average_cost_cents=$3 WHERE store_id=$1 AND product_id=$2',
            [store, item.product_id, average],
          );
          const id = await movement(tx, {
            store,
            product: item.product_id,
            actor: s.actor.id,
            kind: 'COMPRA',
            delta: item.quantity,
            before: st.stock,
            cost: item.unit_cost_cents,
            reference: input.operation_id,
            notes: input.notes,
          });
          movements.push({
            id,
            product_id: item.product_id,
            stock: stockSum(st.stock, item.quantity),
            average_cost_cents: average,
          });
        }
        const journal = await post(tx, {
          store,
          actor: s.actor.id,
          date: today(),
          source: 'COMPRA',
          sourceId: input.operation_id,
          description: 'Ingreso de mercadería',
          lines: [
            debit('201', 'Mercaderías', total),
            credit('421', 'Cuentas por pagar a proveedores', total),
          ],
        });
        const body = {
          operation_id: input.operation_id,
          total_cost_cents: total,
          journal_entry_id: journal,
          movements,
        };
        await op.record(tx, body);
        return { status: 201, body };
      },
      s,
      'inventario.ingresar_compra',
    );
    res.status(result.status).json(result.body);
  });
  r.post([base + '/inventory/adjustments', base + '/inventory/adjust'], sc, async (req, res) => {
    const s = scope(req),
      store = s.store!;
    const input = z
      .object({
        operation_id: uuid,
        product_id: uuid,
        quantity_delta: signedQuantity.refine((v) => v !== 0),
        notes: text(2000),
      })
      .strict()
      .parse(req.body);
    const op = new Operation(input.operation_id, s.actor.id, store, 'inventory.adjustment', input);
    const result = await write(
      c.pool,
      s.actor,
      async (tx) => {
        const replay = await op.replay(tx);
        if (replay) return { status: 200, body: replay };
        await openPeriod(tx, store, today());
        await requireLinkedOrSetup(tx, store, input.product_id);
        await activateProduct(tx, store, input.product_id);
        const st = (await stocks(tx, store, [input.product_id]))[0]!;
        const cost = multiply(st.average_cost_cents, Math.abs(input.quantity_delta));
        const positive = input.quantity_delta > 0;
        const id = await movement(tx, {
          store,
          product: input.product_id,
          actor: s.actor.id,
          kind: positive ? 'AJUSTE_POSITIVO' : 'AJUSTE_NEGATIVO',
          delta: input.quantity_delta,
          before: st.stock,
          cost: st.average_cost_cents,
          reference: input.operation_id,
          operation: input.operation_id,
          notes: input.notes,
        });
        const journal = await post(tx, {
          store,
          actor: s.actor.id,
          date: today(),
          source: 'AJUSTE_INVENTARIO',
          sourceId: input.operation_id,
          description: input.notes,
          lines: positive
            ? [debit('201', 'Mercaderías', cost), credit('759', 'Sobrantes de inventario', cost)]
            : [debit('659', 'Pérdidas de inventario', cost), credit('201', 'Mercaderías', cost)],
        });
        const body = {
          operation_id: input.operation_id,
          movement_id: id,
          journal_entry_id: journal,
          stock: stockSum(st.stock, input.quantity_delta),
        };
        await op.record(tx, body);
        return { status: 201, body };
      },
      s,
      'inventario.ajustar',
    );
    res.status(result.status).json(result.body);
  });
  r.get(base + '/inventory/kardex', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'inventario.ver_kardex');
    const p = page(req.query),
      [from, to] = dates(p),
      args = [s.store, p.product_id ?? null, p.movement_type ?? null, from, to];
    const where =
      'store_id=$1 AND ($2::uuid IS NULL OR product_id=$2) AND ($3::text IS NULL OR movement_type=$3) AND created_at >= $4 AND created_at < $5';
    const total = await scalar<number>(
      c.pool,
      'SELECT count(*) FROM inventory_movements WHERE ' + where,
      args,
    );
    res.json(
      paged(
        await jsonRows(
          c.pool,
          'SELECT to_jsonb(m) FROM inventory_movements m WHERE ' +
            where +
            ' ORDER BY created_at DESC,id DESC LIMIT $6 OFFSET $7',
          [...args, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post(base + '/cash-sessions/open', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      input = z.object({ opening_amount_cents: cents }).strict().parse(req.body);
    const body = await write(
      c.pool,
      s.actor,
      async (tx) => {
        await openPeriod(tx, store, today());
        const id = randomUUID();
        const row = await scalar(
          tx,
          'INSERT INTO cash_sessions(id,store_id,opened_by,opening_amount_cents,expected_cash_cents) VALUES($1,$2,$3,$4,$4) RETURNING to_jsonb(cash_sessions)',
          [id, store, s.actor.id, input.opening_amount_cents],
        );
        await audit(tx, s.actor.id, store, 'cash.open', 'cash_sessions', id, input);
        return row;
      },
      s,
      'caja.abrir_cerrar',
    );
    res.status(201).json(body);
  });
  r.get(base + '/cash-sessions/active', sc, async (req, res) => {
    const s = scope(req);
    if (!can(s, 'caja.abrir_cerrar') && !can(s, 'caja.ver_historial')) throw forbidden();
    const open = await jsonRows(
      c.pool,
      "SELECT to_jsonb(c) FROM cash_sessions c WHERE store_id=$1 AND status='ABIERTA' AND (opened_by=$2 OR $3) ORDER BY opened_at,id",
      [s.store, s.actor.id, can(s, 'caja.ver_historial')],
    );
    res.json({ session: open.find((c) => c.opened_by === s.actor.id) ?? null, open_sessions: open });
  });
  r.post(base + '/cash-sessions/:session_id/expenses', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      session = uuid.parse(req.params.session_id),
      input = z
        .object({ amount_cents: cents.positive(), category: text(60), description: text(2000) })
        .strict()
        .parse(req.body);
    const body = await write(
      c.pool,
      s.actor,
      async (tx) => {
        await openPeriod(tx, store, today());
        const drawer = await cash(tx, store, session);
        cashOwner(drawer, s.actor);
        cashOpen(drawer);
        if ((await cashExpected(tx, drawer)) < input.amount_cents)
          throw conflict('Efectivo insuficiente en caja');
        const id = randomUUID(),
          row = await scalar(
            tx,
            'INSERT INTO cash_expenses(id,cash_session_id,store_id,user_id,amount_cents,category,description) VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING to_jsonb(cash_expenses)',
            [id, session, store, s.actor.id, input.amount_cents, input.category, input.description],
          );
        await post(tx, {
          store,
          actor: s.actor.id,
          date: today(),
          source: 'GASTO_CAJA',
          sourceId: id,
          description: input.description,
          lines: [
            debit('659', 'Gastos de caja chica', input.amount_cents),
            credit('101', 'Efectivo', input.amount_cents),
          ],
        });
        await audit(tx, s.actor.id, store, 'cash.expense', 'cash_expenses', id, {
          amount_cents: input.amount_cents,
        });
        return row;
      },
      s,
      'caja.registrar_gasto',
    );
    res.status(201).json(body);
  });
  r.post(base + '/cash-sessions/:session_id/close', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      id = uuid.parse(req.params.session_id),
      input = z.object({ declared_cash_cents: cents }).strict().parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await openPeriod(tx, store, today());
          const drawer = await cash(tx, store, id);
          cashOwner(drawer, s.actor);
          cashOpen(drawer);
          const expected = await cashExpected(tx, drawer),
            difference = add(input.declared_cash_cents, -expected);
          const row = await scalar(
            tx,
            "UPDATE cash_sessions SET expected_cash_cents=$3,declared_cash_cents=$4,difference_cents=$5,status='CERRADA',closed_by=$6,closed_at=now() WHERE id=$1 AND store_id=$2 RETURNING to_jsonb(cash_sessions)",
            [id, store, expected, input.declared_cash_cents, difference, s.actor.id],
          );
          await audit(tx, s.actor.id, store, 'cash.close', 'cash_sessions', id, {
            expected_cash_cents: expected,
            declared_cash_cents: input.declared_cash_cents,
            difference_cents: difference,
          });
          return row;
        },
        s,
        'caja.abrir_cerrar',
      ),
    );
  });
  r.post(base + '/sales', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      input = saleSchema.parse(req.body);
    input.items = groupItems(input.items);
    if (['EFECTIVO', 'MIXTO'].includes(input.payment_method) && !input.cash_session_id)
      throw bad('Efectivo/MIXTO requiere cash_session_id');
    if (input.payment_method === 'MIXTO' && input.cash_amount_cents === null)
      throw bad('MIXTO requiere cash_amount_cents explícito');
    const { customer_type, customer_name, customer_doc, customer_address, ...saleFields } = input;
    if (customer_type !== 'RAPIDA' && !customer_name)
      throw bad(
        customer_type === 'PERSONA'
          ? 'La venta a persona requiere el nombre del cliente'
          : 'La venta a empresa requiere la razón social',
      );
    if (customer_type === 'EMPRESA' && !/^[0-9]{11}$/.test(customer_doc ?? ''))
      throw bad('La venta a empresa requiere un RUC de 11 dígitos');
    // Preserve v2.3 operation hashes for quick sales with no customer details.
    const hashInput =
      customer_type === 'RAPIDA' &&
      customer_name === null &&
      customer_doc === null &&
      customer_address === null
        ? saleFields
        : input;
    const op = new Operation(input.operation_id, s.actor.id, store, 'sales.create', hashInput);
    const result = await write(
      c.pool,
      s.actor,
      async (tx) => {
        const replay = await op.replay(tx);
        if (replay) return { status: 200, body: { ...quickCustomer, ...replay } };
        const prior = (
          await rows(
            tx,
            'SELECT id,store_id,user_id,operation_hash FROM sales WHERE operation_id=$1 FOR UPDATE',
            [input.operation_id],
          )
        )[0];
        if (prior) {
          if (prior.store_id !== store || prior.user_id !== s.actor.id || prior.operation_hash !== op.hash)
            throw conflict('operation_id ya está asociado a otra solicitud');
          const body = await saleView(tx, store, prior.id);
          await op.record(tx, body);
          return { status: 200, body };
        }
        await openPeriod(tx, store, today());
        if (input.cash_session_id) {
          const drawer = await cash(tx, store, input.cash_session_id);
          cashOpen(drawer);
          cashOwner(drawer, s.actor);
        }
        const locked = await stocks(
          tx,
          store,
          input.items.map((i) => i.product_id),
        );
        let total = 0,
          cost = 0;
        for (const [index, st] of locked.entries()) {
          const item = input.items[index]!;
          if (st.stock < item.quantity) throw conflict('Stock insuficiente');
          total = add(total, multiply(st.sale_price_cents, item.quantity));
          cost = add(cost, multiply(st.average_cost_cents, item.quantity));
        }
        const cashAmount = cashComponent(input.payment_method, total, input.cash_amount_cents),
          receipt = await one(
            tx,
            'UPDATE stores SET next_receipt_number=next_receipt_number+1 WHERE id=$1 RETURNING receipt_series,next_receipt_number-1 AS number',
            [store],
          ),
          id = randomUUID();
        await tx.query(
          `INSERT INTO sales(id,operation_id,operation_hash,store_id,cash_session_id,user_id,channel,payment_method,
            receipt_series,receipt_number,total_cents,total_cost_cents,cash_amount_cents,customer_type,customer_name,customer_doc,customer_address)
            VALUES($1,$2,$3,$4,$5,$6,'POS',$7,$8,$9,$10,$11,$12,$13,$14,$15,$16)`,
          [
            id,
            input.operation_id,
            op.hash,
            store,
            input.cash_session_id,
            s.actor.id,
            input.payment_method,
            receipt.receipt_series,
            receipt.number,
            total,
            cost,
            cashAmount,
            customer_type,
            customer_name,
            customer_doc,
            customer_address,
          ],
        );
        for (const [index, st] of locked.entries()) {
          const item = input.items[index]!;
          await tx.query(
            'INSERT INTO sale_items(id,sale_id,product_id,product_sku_snapshot,product_name_snapshot,quantity,unit_price_cents,unit_cost_cents,subtotal_cents) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)',
            [
              randomUUID(),
              id,
              item.product_id,
              st.sku,
              st.name,
              item.quantity,
              st.sale_price_cents,
              st.average_cost_cents,
              multiply(st.sale_price_cents, item.quantity),
            ],
          );
          await movement(tx, {
            store,
            product: item.product_id,
            actor: s.actor.id,
            kind: 'VENTA_POS',
            delta: -item.quantity,
            before: st.stock,
            cost: st.average_cost_cents,
            reference: id,
          });
        }
        await post(tx, {
          store,
          actor: s.actor.id,
          date: today(),
          source: 'VENTA',
          sourceId: id,
          description: 'Venta POS',
          lines: [
            debit('101', 'Efectivo', cashAmount),
            debit('104', 'Pagos digitales', total - cashAmount),
            credit('701', 'Ventas', total),
            debit('691', 'Costo de ventas', cost),
            credit('201', 'Mercaderías', cost),
          ],
        });
        const body = await saleView(tx, store, id);
        if (body.items.length !== input.items.length || !body.receipt_series || !body.receipt_number)
          throw conflict('No se pudo completar el comprobante de venta');
        await op.record(tx, body);
        return { status: 201, body };
      },
      s,
      'pos.vender',
    );
    res.status(result.status).json(result.body);
  });
  r.post(base + '/sales/:sale_id/void', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      id = uuid.parse(req.params.sale_id),
      input = z
        .object({ notes: optional(text(2000)) })
        .strict()
        .parse(req.body ?? {}),
      notes = input.notes ?? 'Anulación de venta';
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const sale = await one(
            tx,
            'SELECT status,cash_session_id,cash_amount_cents FROM sales WHERE id=$1 AND store_id=$2 FOR UPDATE',
            [id, store],
          );
          if (sale.status === 'ANULADA') return saleView(tx, store, id);
          await openPeriod(tx, store, today());
          if (sale.cash_amount_cents > 0) {
            if (!sale.cash_session_id) throw conflict('Venta sin caja de efectivo');
            const drawer = await cash(tx, store, sale.cash_session_id);
            cashOpen(drawer);
            if ((await cashExpected(tx, drawer)) < sale.cash_amount_cents)
              throw conflict('Efectivo insuficiente para la devolución');
          }
          const items = await rows(
              tx,
              'SELECT product_id,quantity,unit_cost_cents FROM sale_items WHERE sale_id=$1 ORDER BY product_id FOR UPDATE',
              [id],
            ),
            locked = await stocks(
              tx,
              store,
              items.map((i) => i.product_id),
              false,
            );
          await tx.query("UPDATE sales SET status='ANULADA' WHERE id=$1", [id]);
          for (const [index, st] of locked.entries()) {
            const item = items[index]!;
            const average = weightedAverage(
              st.stock,
              st.average_cost_cents,
              item.quantity,
              item.unit_cost_cents,
            );
            await tx.query(
              'UPDATE store_products SET average_cost_cents=$3 WHERE store_id=$1 AND product_id=$2',
              [store, item.product_id, average],
            );
            await movement(tx, {
              store,
              product: item.product_id,
              actor: s.actor.id,
              kind: 'ANULACION_VENTA',
              delta: item.quantity,
              before: st.stock,
              cost: item.unit_cost_cents,
              reference: id,
              notes,
            });
          }
          const original = (
            await rows(
              tx,
              "SELECT id FROM journal_entries WHERE source_type='VENTA' AND source_id=$1 AND store_id=$2 FOR UPDATE",
              [id, store],
            )
          )[0];
          if (original) {
            const lines = await rows(
              tx,
              'SELECT account_code,account_name,credit_cents AS debit_cents,debit_cents AS credit_cents FROM journal_lines WHERE entry_id=$1 ORDER BY id',
              [original.id],
            );
            await post(tx, {
              store,
              actor: s.actor.id,
              date: today(),
              source: 'ANULACION_VENTA',
              sourceId: id,
              description: notes,
              reversal: original.id,
              lines: lines as import('../domain/money.js').Line[],
            });
          }
          await tx.query('SET CONSTRAINTS ALL IMMEDIATE');
          await audit(tx, s.actor.id, store, 'sales.void', 'sales', id, { notes });
          return saleView(tx, store, id);
        },
        s,
        'pos.anular_venta',
      ),
    );
  });
  r.post(base + '/staff-payments', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!,
      input = z
        .object({
          operation_id: uuid,
          user_id: uuid,
          amount_cents: cents.positive(),
          period_label: text(60),
          payment_method: payment,
          cash_amount_cents: optional(cents),
          notes: optional(z.string()),
        })
        .strict()
        .parse(req.body);
    const cashAmount = cashComponent(input.payment_method, input.amount_cents, input.cash_amount_cents),
      op = new Operation(input.operation_id, s.actor.id, store, 'staff.payment', input);
    const result = await write(
      c.pool,
      s.actor,
      async (tx) => {
        const replay = await op.replay(tx);
        if (replay) return { status: 200, body: replay };
        await openPeriod(tx, store, today());
        await one(
          tx,
          'SELECT a.id FROM user_store_assignments a JOIN users u ON u.id=a.user_id JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id WHERE a.user_id=$1 AND a.store_id=$2 AND a.is_active AND u.is_active AND r.is_active FOR UPDATE OF a',
          [input.user_id, store],
        );
        const id = randomUUID(),
          body = await scalar(
            tx,
            'INSERT INTO staff_payments(id,operation_id,store_id,user_id,paid_by,amount_cents,period_label,payment_method,notes) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) RETURNING to_jsonb(staff_payments)',
            [
              id,
              input.operation_id,
              store,
              input.user_id,
              s.actor.id,
              input.amount_cents,
              input.period_label,
              input.payment_method,
              input.notes,
            ],
          );
        await post(tx, {
          store,
          actor: s.actor.id,
          date: today(),
          source: 'PAGO_PERSONAL',
          sourceId: id,
          description: 'Pago fijo al colaborador',
          lines: [
            debit('621', 'Gastos de personal', input.amount_cents),
            credit('101', 'Efectivo', cashAmount),
            credit('104', 'Bancos y pagos digitales', input.amount_cents - cashAmount),
          ],
        });
        await op.record(tx, body);
        return { status: 201, body };
      },
      s,
      'personal.registrar_pago',
    );
    res.status(result.status).json(result.body);
  });
  r.get(base + '/sales', sc, async (req, res) => {
    const s = scope(req);
    requireSalesHistory(s);
    const p = page(req.query);
    const [from, to] = dates(p);
    // The existing sales.user_id column identifies the cashier for a POS sale.
    const seller = s.actor.system_role === 'NONE' ? s.actor.id : null;
    const args = [s.store, from, to, seller];
    const where =
      's.store_id=$1 AND s.created_at >= $2 AND s.created_at < $3 AND ($4::uuid IS NULL OR s.user_id=$4)';
    const total = await scalar<number>(c.pool, 'SELECT count(*) FROM sales s WHERE ' + where, args);
    const items = await jsonRows(
      c.pool,
      `SELECT ${saleProjection} FROM sales s WHERE ${where}
      ORDER BY s.created_at DESC,s.id DESC LIMIT $5 OFFSET $6`,
      [...args, p.limit, p.offset],
    );
    res.json(paged(items, total, p));
  });
  r.get(base + '/sales/:sale_id', sc, async (req, res) => {
    const s = scope(req);
    requireSalesHistory(s);
    res.json(
      await saleView(
        c.pool,
        s.store!,
        uuid.parse(req.params.sale_id),
        s.actor.system_role === 'NONE' ? s.actor.id : null,
      ),
    );
  });
  for (const spec of [
    {
      path: 'cash-sessions',
      table: 'cash_sessions',
      alias: 'c',
      field: 'opened_at',
      permission: 'caja.ver_historial',
    },
    {
      path: 'staff-payments',
      table: 'staff_payments',
      alias: 'p',
      field: 'paid_at',
      permission: 'personal.ver',
    },
  ]) {
    r.get(base + '/' + spec.path, sc, async (req, res) => {
      const s = scope(req);
      if (s.actor.system_role === 'SUPER_ADMIN') throw forbidden();
      requirePermission(s, spec.permission);
      const p = page(req.query),
        [from, to] = dates(p),
        where = `store_id=$1 AND ${spec.field}>=$2 AND ${spec.field}<$3`,
        args = [s.store, from, to];
      const total = await scalar<number>(c.pool, `SELECT count(*) FROM ${spec.table} WHERE ${where}`, args),
        items = await jsonRows(
          c.pool,
          `SELECT to_jsonb(${spec.alias}) FROM ${spec.table} ${spec.alias} WHERE ${where} ORDER BY ${spec.field} DESC,id DESC LIMIT $4 OFFSET $5`,
          [...args, p.limit, p.offset],
        );
      res.json(paged(items, total, p));
    });
  }
}
