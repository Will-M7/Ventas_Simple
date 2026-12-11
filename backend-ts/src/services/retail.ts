import { randomUUID } from 'node:crypto';
import { rows, one, type PoolClient } from '../db/index.js';
import { bad, conflict, forbidden } from '../utils/errors.js';
import { stockSum, safe } from '../domain/money.js';
import type { Actor } from './access.js';
export interface Stock {
  product_id: string;
  sale_price_cents: number;
  average_cost_cents: number;
  stock: number;
  sku: string;
  name: string;
}
export async function stocks(
  tx: PoolClient,
  store: string,
  ids: string[],
  activeOnly = true,
): Promise<Stock[]> {
  const result = await rows<Stock>(
    tx,
    'SELECT sp.product_id,sp.sale_price_cents,sp.average_cost_cents,sp.stock,p.sku,p.name FROM store_products sp JOIN products p ON p.id=sp.product_id WHERE sp.store_id=$1 AND sp.product_id=ANY($2) AND ((p.is_active AND sp.is_active) OR NOT $3) ORDER BY sp.product_id FOR UPDATE OF sp',
    [store, ids, activeOnly],
  );
  if (result.length !== ids.length) throw bad('Producto inactivo o sin configuración en la tienda');
  return result;
}
export interface Movement {
  store: string;
  product: string;
  actor: string | null;
  kind: string;
  delta: number;
  before: number;
  cost: number;
  reference: string;
  operation?: string | null;
  notes?: string | null;
}
export async function movement(tx: PoolClient, m: Movement): Promise<string> {
  if (m.before + m.delta < 0) throw conflict('Stock insuficiente');
  const after = stockSum(m.before, m.delta);
  const id = randomUUID();
  await tx.query(
    'INSERT INTO inventory_movements(id,operation_id,store_id,product_id,user_id,movement_type,quantity_delta,stock_before,stock_after,unit_cost_cents,reference_id,notes) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12)',
    [
      id,
      m.operation ?? null,
      m.store,
      m.product,
      m.actor,
      m.kind,
      m.delta,
      m.before,
      after,
      m.cost,
      m.reference,
      m.notes ?? null,
    ],
  );
  return id;
}
export interface Cash {
  id: string;
  opened_by: string;
  status: string;
  opening_amount_cents: number;
}
export const cash = (tx: PoolClient, store: string, id: string): Promise<Cash> =>
  one<Cash>(
    tx,
    'SELECT id,opened_by,status,opening_amount_cents FROM cash_sessions WHERE store_id=$1 AND id=$2 FOR UPDATE',
    [store, id],
  );
export function cashOwner(c: Cash, actor: Actor): void {
  if (c.opened_by !== actor.id && actor.system_role !== 'SUPER_ADMIN') throw forbidden();
}
export function cashOpen(c: Cash): void {
  if (c.status !== 'ABIERTA') throw conflict('La caja ya está cerrada');
}
export async function cashExpected(tx: PoolClient, c: Cash): Promise<number> {
  const sums = await one(
    tx,
    "SELECT (SELECT COALESCE(sum(cash_amount_cents),0)::bigint FROM sales WHERE cash_session_id=$1 AND status='COMPLETADA') AS sales,(SELECT COALESCE(sum(amount_cents),0)::bigint FROM cash_expenses WHERE cash_session_id=$1) AS expenses,(SELECT COALESCE(sum(amount_cents),0)::bigint FROM cash_movements WHERE cash_session_id=$1) AS movements",
    [c.id],
  );
  return safe(
    BigInt(c.opening_amount_cents) + BigInt(sums.sales) - BigInt(sums.expenses) - BigInt(sums.movements),
  );
}

/** A valid global product can be configured by stock-entry routes without a separate price step. */
export async function activateProduct(tx: PoolClient, store: string, product: string): Promise<void> {
  await one(tx, 'SELECT id FROM products WHERE id=$1 AND is_active FOR SHARE', [product]);
  await tx.query(
    'INSERT INTO store_products(store_id,product_id,sale_price_cents,is_active) VALUES($1,$2,0,TRUE) ON CONFLICT(store_id,product_id) DO UPDATE SET is_active=TRUE',
    [store, product],
  );
}
