import type { PoolClient } from '../db/index.js';
import { add, multiply, stockSum, weightedAverage } from '../domain/money.js';
import { activateProduct, stocks, movement } from './retail.js';

export interface PurchaseItem {
  product_id: string;
  quantity: number;
  unit_cost_cents: number;
}
/** Call within the operation transaction, with grouped items sorted by product_id. */
export async function receiveStock(
  tx: PoolClient,
  store: string,
  actor: string,
  reference: string,
  items: PurchaseItem[],
  notes?: string | null,
  kind: 'COMPRA' | 'AJUSTE_POSITIVO' = 'COMPRA',
) {
  for (const item of items) await activateProduct(tx, store, item.product_id);
  const locked = await stocks(
    tx,
    store,
    items.map((item) => item.product_id),
  );
  let total = 0;
  const movements = [];
  for (const [index, st] of locked.entries()) {
    const item = items[index]!;
    const average = weightedAverage(st.stock, st.average_cost_cents, item.quantity, item.unit_cost_cents);
    total = add(total, multiply(item.unit_cost_cents, item.quantity));
    await tx.query('UPDATE store_products SET average_cost_cents=$3 WHERE store_id=$1 AND product_id=$2', [
      store,
      item.product_id,
      average,
    ]);
    const id = await movement(tx, {
      store,
      product: item.product_id,
      actor,
      kind,
      delta: item.quantity,
      before: st.stock,
      cost: item.unit_cost_cents,
      reference,
      notes,
    });
    movements.push({
      id,
      product_id: item.product_id,
      stock: stockSum(st.stock, item.quantity),
      average_cost_cents: average,
    });
  }
  return { total, movements };
}
