import type { Router } from 'express';
import { z } from 'zod';
import { randomUUID } from 'node:crypto';
import { DateTime } from 'luxon';
import { type Context, scope, scoped, auth } from './context.js';
import { requirePermission, can, write, economist, lockStore } from '../services/access.js';
import { Operation, openPeriod, post, audit } from '../services/ledger.js';
import { scalar, one, rows, jsonRows, transaction, type PoolClient } from '../db/index.js';
import { metricsSql, topSql, webSql } from '../db/report-sql.js';
import { add, balanced } from '../domain/money.js';
import { uuid, optional, text, cents, date, today, page, dates, paged } from '../utils/validation.js';
import { forbidden } from '../utils/errors.js';
const keys = [
  'net_sales_cents',
  'cogs_cents',
  'gross_profit_cents',
  'petty_cash_expenses_cents',
  'administration_expenses_cents',
  'staff_payments_cents',
  'net_profit_cents',
  'sales_count',
  'active_cash_sessions_count',
  'cash_discrepancy_cents',
  'inventory_valuation_cents',
  'low_stock_count',
];
const financial = [
  'cogs_cents',
  'gross_profit_cents',
  'petty_cash_expenses_cents',
  'administration_expenses_cents',
  'staff_payments_cents',
  'net_profit_cents',
  'profit_state',
  'cash_discrepancy_cents',
  'inventory_valuation_cents',
];
async function metrics(
  tx: PoolClient,
  store: string,
  from: string,
  to: string,
): Promise<Record<string, any>> {
  const m = await one(tx, metricsSql, [store, from, to]);
  m.gross_profit_cents = add(m.net_sales_cents, -m.cogs_cents);
  m.net_profit_cents = add(
    add(m.gross_profit_cents, -add(m.petty_cash_expenses_cents, m.administration_expenses_cents)),
    -m.staff_payments_cents,
  );
  m.profit_state = m.net_profit_cents > 0 ? 'GANANCIA' : m.net_profit_cents < 0 ? 'PERDIDA' : 'EQUILIBRIO';
  m.top_products = await jsonRows(tx, topSql, [store, from, to]);
  m.web_orders = await scalar(tx, webSql, [store, from, to]);
  return m;
}
export function reportRoutes(r: Router, c: Context): void {
  const sc = scoped(c);
  r.get('/stores/:store_id/dashboard', sc, async (req, res) => {
    const s = scope(req);
    if (!can(s, 'dashboard.operativo_tienda') && !can(s, 'dashboard.finanzas_tienda')) throw forbidden();
    const [from, to] = dates(page(req.query));
    res.json(
      await transaction(
        c.pool,
        async (tx) => {
          const m = await metrics(tx, s.store!, from, to);
          m.store_id = s.store;
          if (!can(s, 'dashboard.finanzas_tienda')) {
            for (const key of [...financial, 'net_sales_cents']) delete m[key];
            m.top_products = m.top_products.map((item: Record<string, unknown>) => ({
              product_id: item.product_id,
              product_name: item.product_name,
              quantity: item.quantity,
            }));
            m.web_orders = { pending_count: m.web_orders.pending_count, paid_count: m.web_orders.paid_count };
          }
          return m;
        },
        true,
      ),
    );
  });
  r.get('/accounting/global-dashboard', sc, async (req, res) => {
    economist(auth(req));
    const [from, to] = dates(page(req.query));
    res.json(
      await transaction(
        c.pool,
        async (tx) => {
          const stores = await rows(tx, 'SELECT id,code,name,is_active FROM stores ORDER BY code,id'),
            total: Record<string, any> = Object.fromEntries(keys.map((k) => [k, 0])),
            web: Record<string, number> = {
              pending_count: 0,
              pending_cents: 0,
              paid_count: 0,
              paid_cents: 0,
            },
            by_store = [];
          for (const store of stores) {
            const m = await metrics(tx, store.id, from, to);
            for (const key of keys) total[key] = add(total[key], m[key]);
            for (const key of Object.keys(web)) web[key] = add(web[key]!, m.web_orders[key]);
            by_store.push({
              ...m,
              store_id: store.id,
              code: store.code,
              name: store.name,
              is_active: store.is_active,
            });
          }
          return { ...total, by_store, web_orders: web };
        },
        true,
      ),
    );
  });
  r.get('/accounting/journal', async (req, res) => {
    economist(auth(req));
    const p = page(req.query),
      [from, to] = dates(p),
      start = DateTime.fromISO(from).setZone('America/Lima').toISODate(),
      end = DateTime.fromISO(to).setZone('America/Lima').toISODate(),
      args = [p.store_id ?? null, p.source_type ?? null, start, end],
      where =
        '($1::uuid IS NULL OR store_id=$1) AND ($2::text IS NULL OR source_type=$2) AND entry_date >= $3 AND entry_date < $4',
      total = await scalar<number>(c.pool, 'SELECT count(*) FROM journal_entries WHERE ' + where, args);
    res.json(
      paged(
        await jsonRows(
          c.pool,
          "SELECT (to_jsonb(e)-'posting_txid')||jsonb_build_object('lines',(SELECT jsonb_agg(to_jsonb(l) ORDER BY l.id) FROM journal_lines l WHERE l.entry_id=e.id)) FROM journal_entries e WHERE " +
            where +
            ' ORDER BY entry_date DESC,id DESC LIMIT $5 OFFSET $6',
          [...args, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post('/accounting/adjustments', async (req, res) => {
    const a = auth(req);
    economist(a);
    const input = z
      .object({
        operation_id: optional(uuid),
        store_id: uuid,
        entry_date: optional(z.string()),
        description: text(2000),
        lines: z
          .array(
            z
              .object({
                account_code: text(20),
                account_name: text(80),
                debit_cents: cents.default(0),
                credit_cents: cents.default(0),
              })
              .strict(),
          )
          .min(2)
          .max(1000),
      })
      .strict()
      .parse(req.body);
    balanced(input.lines);
    const day = input.entry_date ? date(input.entry_date) : today(),
      op = input.operation_id
        ? new Operation(input.operation_id, a.id, input.store_id, 'accounting.adjustment', input)
        : null;
    const result = await write(c.pool, a, async (tx) => {
      await lockStore(tx, input.store_id);
      const replay = await op?.replay(tx);
      if (replay) return { status: 200, body: replay };
      await openPeriod(tx, input.store_id, day);
      const id = await post(tx, {
          store: input.store_id,
          actor: a.id,
          date: day,
          source: 'AJUSTE_CONTABLE',
          sourceId: input.operation_id,
          description: input.description,
          lines: input.lines,
        }),
        body = { id, store_id: input.store_id, entry_date: day };
      await audit(tx, a.id, input.store_id, 'accounting.adjustment', 'journal_entries', id!);
      await op?.record(tx, body);
      return { status: 201, body };
    });
    res.status(result.status).json(result.body);
  });
  r.get('/accounting/periods', async (req, res) => {
    economist(auth(req));
    const p = page(req.query),
      total = await scalar<number>(
        c.pool,
        'SELECT count(*) FROM accounting_periods WHERE $1::uuid IS NULL OR store_id=$1',
        [p.store_id ?? null],
      );
    res.json(
      paged(
        await jsonRows(
          c.pool,
          'SELECT to_jsonb(p) FROM accounting_periods p WHERE $1::uuid IS NULL OR store_id=$1 ORDER BY year_month DESC,store_id NULLS FIRST,id LIMIT $2 OFFSET $3',
          [p.store_id ?? null, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post('/accounting/periods/close', async (req, res) => {
    const a = auth(req);
    economist(a);
    const input = z
      .object({ store_id: optional(uuid), year_month: z.string().regex(/^\d{4}-(0[1-9]|1[0-2])$/) })
      .strict()
      .parse(req.body);
    date(input.year_month + '-01');
    res.json(
      await write(c.pool, a, async (tx) => {
        if (input.store_id) await one(tx, 'SELECT id FROM stores WHERE id=$1 FOR UPDATE', [input.store_id]);
        const previous = (
            await rows(
              tx,
              'SELECT id,status FROM accounting_periods WHERE store_id IS NOT DISTINCT FROM $1 AND year_month=$2 ORDER BY id FOR UPDATE',
              [input.store_id, input.year_month],
            )
          )[0],
          id = previous?.id ?? randomUUID();
        if (previous) {
          if (previous.status !== 'CERRADO')
            await tx.query(
              "UPDATE accounting_periods SET status='CERRADO',closed_by=$2,closed_at=now() WHERE id=$1",
              [id, a.id],
            );
        } else
          await tx.query(
            "INSERT INTO accounting_periods(id,store_id,year_month,status,closed_by,closed_at) VALUES($1,$2,$3,'CERRADO',$4,now())",
            [id, input.store_id, input.year_month, a.id],
          );
        await audit(tx, a.id, input.store_id, 'accounting.close_period', 'accounting_periods', id);
        return scalar(tx, 'SELECT to_jsonb(p) FROM accounting_periods p WHERE id=$1', [id]);
      }),
    );
  });
}
