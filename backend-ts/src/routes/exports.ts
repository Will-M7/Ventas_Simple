import type { Router } from 'express';
import { DateTime } from 'luxon';
import { z } from 'zod';
import { scope, scoped, type Context } from './context.js';
import { can, requirePermission } from '../services/access.js';
import { rows, scalar } from '../db/index.js';
import { page } from '../utils/validation.js';
import { productSearch } from '../services/product-search.js';
import { inventoryPdf, inventoryXlsx, type Report, type Item } from '../services/inventory-report.js';
import { Semaphore } from '../utils/semaphore.js';

const slots = new Semaphore(2, 'export_busy');
export function registerExports(r: Router, c: Context) {
  r.get('/branches/:store_id/products/export', scoped(c), async (req, res) => {
    const s = scope(req);
    if (!can(s, 'inventario.ver')) requirePermission(s, 'productos.ver');
    const costs =
      s.actor.is_root_admin ||
      can(s, 'dashboard.finanzas_tienda') ||
      can(s, 'dashboard.consolidado_global') ||
      can(s, 'inventario.ingresar_compra');
    const format = z.enum(['xlsx', 'pdf']).parse(req.query.format);
    const { q, status } = page(req.query);
    const filter = z
      .enum(['ALL', 'EN_STOCK', 'STOCK_BAJO', 'SIN_STOCK', 'IN_STOCK', 'LOW_STOCK', 'OUT_OF_STOCK'])
      .parse(status?.trim().toUpperCase().replaceAll(' ', '_') || 'ALL');
    const index = [
      ['EN_STOCK', 'IN_STOCK'],
      ['STOCK_BAJO', 'LOW_STOCK'],
      ['SIN_STOCK', 'OUT_OF_STOCK'],
    ].findIndex((group) => group.includes(filter));
    const data = await slots.run(async () => {
      const name = await scalar<string>(c.pool, 'SELECT name FROM stores WHERE id=$1', [s.store]);
      const items = await rows<Item>(
        c.pool,
        `SELECT * FROM (
 SELECT p.barcode,p.name,p.category_name,p.brand_name,sp.stock,sp.min_stock,sp.sale_price_cents,sp.is_available_web,
 CASE WHEN sp.stock<=0 THEN 2 WHEN sp.stock<=sp.min_stock THEN 1 ELSE 0 END AS state
 ${costs ? ',sp.average_cost_cents' : ''}
 FROM catalog_products p JOIN store_products sp ON sp.product_id=p.id
 WHERE sp.store_id=$1 AND p.is_active AND sp.is_active AND ${productSearch('$2', true)}
 ) stock WHERE ($3=-1 OR state=$3) ORDER BY name,barcode`,
        [s.store, q ? '%' + q + '%' : null, index],
      );
      const report: Report = {
        name,
        items,
        costs,
        date: DateTime.now().setZone('America/Lima').toFormat('dd/MM/yyyy HH:mm') + ' (Lima)',
      };
      return format === 'xlsx' ? inventoryXlsx(report) : inventoryPdf(report);
    });
    res
      .set('Cache-Control', 'private, no-store')
      .set('Content-Disposition', `attachment; filename="inventario-${s.store}.${format}"`)
      .type(
        format === 'pdf'
          ? 'application/pdf'
          : 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      )
      .send(data);
  });
}
