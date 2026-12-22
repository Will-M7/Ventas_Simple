import { randomInt } from 'node:crypto';
import { one, scalar, type DB } from '../db/index.js';
import { ApiError } from '../utils/errors.js';

export const setupEnded =
  'Período inicial de 7 días finalizado. Todo ingreso de productos nuevos o stock debe registrarse desde Compras / Gastos.';

export function isWithinInitialSetupWindow(branch: { created_at: Date | string }, now = new Date()) {
  const elapsed = now.getTime() - new Date(branch.created_at).getTime();
  return elapsed >= 0 && elapsed <= 7 * 24 * 60 * 60 * 1000;
}

export async function setupWindow(db: DB, store: string) {
  const branch = await one<{ created_at: Date; server_time: Date }>(
    db,
    'SELECT created_at,clock_timestamp() AS server_time FROM stores WHERE id=$1',
    [store],
  );
  return { ...branch, within_initial_setup: isWithinInitialSetupWindow(branch, branch.server_time) };
}

export async function requireSetup(db: DB, store: string) {
  if (!(await setupWindow(db, store)).within_initial_setup)
    throw new ApiError(403, 'initial_setup_ended', setupEnded);
}

export async function requireLinkedOrSetup(db: DB, store: string, product: string) {
  const linked = await scalar<boolean>(
    db,
    'SELECT EXISTS(SELECT 1 FROM store_products WHERE store_id=$1 AND product_id=$2)',
    [store, product],
  );
  if (!linked) await requireSetup(db, store);
}

export async function nextBarcode(db: DB, length: '8' | '13' = '13') {
  for (;;) {
    const digits = '2' + Array.from({ length: Number(length) - 2 }, () => randomInt(10)).join('');
    const sum = [...digits].reduce(
      (sum, digit, index) => sum + Number(digit) * ((digits.length - index) % 2 ? 3 : 1),
      0,
    );
    const barcode = digits + ((10 - (sum % 10)) % 10);
    if (!(await scalar(db, 'SELECT EXISTS(SELECT 1 FROM products WHERE barcode=$1 OR sku=$1)', [barcode])))
      return barcode;
  }
}
