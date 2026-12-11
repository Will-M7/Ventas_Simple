import type { Router } from 'express';
import { z } from 'zod';
import { auth, type Context } from './context.js';
import { globalScreen } from '../services/access.js';
import { jsonRows, scalar, transaction } from '../db/index.js';
import { page, paged, date } from '../utils/validation.js';
import { bad } from '../utils/errors.js';

/** Read models are projected from immutable ledgers and historical item snapshots. */
const feed = `WITH events AS (
  SELECT s.id,s.store_id,s.user_id AS actor_id,s.created_at AS occurred_at,'VENTA'::text AS event_type,
    to_jsonb(s)-'operation_hash'-'posting_txid' || jsonb_build_object('items',COALESCE((
      SELECT jsonb_agg(to_jsonb(i)-'id'-'sale_id' ORDER BY i.product_name_snapshot,i.id) FROM sale_items i WHERE i.sale_id=s.id
    ),'[]'::jsonb)) AS details FROM sales s
  UNION ALL
  SELECT m.id,m.store_id,m.user_id,m.created_at,
    CASE WHEN m.movement_type='COMPRA' THEN 'COMPRA' ELSE 'AJUSTE_INVENTARIO' END,
    to_jsonb(m) || jsonb_build_object('product_name',p.name)
    FROM inventory_movements m JOIN products p ON p.id=m.product_id
    WHERE m.movement_type IN ('COMPRA','AJUSTE_POSITIVO','AJUSTE_NEGATIVO')
  UNION ALL
  SELECT c.id,c.store_id,c.opened_by,c.opened_at,'APERTURA_CAJA',
    jsonb_build_object('opening_amount_cents',c.opening_amount_cents,'cash_session_id',c.id)
    FROM cash_sessions c
  UNION ALL
  SELECT c.id,c.store_id,c.closed_by,c.closed_at,'CIERRE_CAJA',
    to_jsonb(c) FROM cash_sessions c WHERE c.closed_at IS NOT NULL
  UNION ALL
  SELECT x.id,x.store_id,x.user_id,x.created_at,'GASTO_CAJA',to_jsonb(x) FROM cash_expenses x
  UNION ALL
  SELECT e.id,e.store_id,e.created_by,e.created_at,'GASTO',to_jsonb(e)||jsonb_build_object('receipt_url','/api/v2/receipts/'||regexp_replace(e.receipt_path,'^.*/','')) FROM store_expenses e
  UNION ALL
  SELECT p.id,p.store_id,p.paid_by,p.paid_at,'PAGO_PERSONAL',
    to_jsonb(p) || jsonb_build_object('payee_name',u.full_name) FROM staff_payments p JOIN users u ON u.id=p.user_id
    WHERE u.system_role<>'ECONOMISTA'
  UNION ALL
  SELECT o.id,o.store_id,NULL::uuid,o.created_at,'PEDIDO_WEB',
    jsonb_build_object('order_code',o.order_code,'customer_name',o.customer_name,'status',o.status,'total_cents',o.total_cents,
      'items',COALESCE((SELECT jsonb_agg(to_jsonb(i)-'id'-'web_order_id' ORDER BY i.product_name_snapshot,i.id) FROM web_order_items i WHERE i.web_order_id=o.id),'[]'::jsonb))
    FROM web_orders o
  UNION ALL
  SELECT a.id,a.store_id,a.actor_user_id,a.created_at,CASE WHEN a.target_table='web_orders' THEN 'PEDIDO_WEB' WHEN a.action='sales.void' THEN 'ANULACION_VENTA' ELSE 'ADMINISTRACION' END,
    jsonb_build_object('action',a.action,'target_table',a.target_table,'target_id',a.target_id,'changes',a.details,
      'target_name',CASE WHEN a.target_table='users' THEN (SELECT full_name FROM users WHERE id=a.target_id)
        WHEN a.target_table='store_roles' THEN (SELECT name FROM store_roles WHERE id=a.target_id)
        WHEN a.target_table='stores' THEN (SELECT name FROM stores WHERE id=a.target_id) END)
    FROM audit_logs a WHERE a.action NOT IN ('cash.open','cash.close','cash.expense') AND NOT EXISTS (SELECT 1 FROM users u WHERE u.system_role='ECONOMISTA' AND (u.id=a.actor_user_id OR (a.target_table='users' AND u.id=a.target_id)))
), filtered AS (
  SELECT e.*,st.name AS store_name,u.full_name AS responsible FROM events e
  LEFT JOIN stores st ON st.id=e.store_id LEFT JOIN users u ON u.id=e.actor_id
  WHERE ($1::uuid IS NULL OR e.store_id=$1) AND ($2::text IS NULL OR e.event_type=$2)
    AND ($3::date IS NULL OR e.occurred_at >= ($3::date::timestamp AT TIME ZONE 'America/Lima'))
    AND ($4::date IS NULL OR e.occurred_at < (($4::date+1)::timestamp AT TIME ZONE 'America/Lima'))
    AND (u.system_role IS NULL OR u.system_role<>'ECONOMISTA')
)`;
export function auditFeedRoutes(r: Router, c: Context): void {
  r.get('/admin/audit-feed', async (req, res) => {
    globalScreen(auth(req), 'auditoria');
    const p = page(req.query);
    const type = z
      .enum([
        'VENTA',
        'COMPRA',
        'AJUSTE_INVENTARIO',
        'APERTURA_CAJA',
        'CIERRE_CAJA',
        'ADMINISTRACION',
        'GASTO_CAJA',
        'GASTO',
        'PAGO_PERSONAL',
        'PEDIDO_WEB',
        'ANULACION_VENTA',
      ])
      .optional()
      .parse(req.query.event_type);
    const from = p.from ? date(p.from) : null,
      to = p.to ? date(p.to) : null;
    if (from && to && from > to) throw bad('Rango de fechas invertido');
    const args = [p.store_id ?? null, type ?? null, from, to];
    res.json(
      await transaction(
        c.pool,
        async (tx) => {
          const total = await scalar<number>(tx, feed + ' SELECT count(*) FROM filtered', args);
          const items = await jsonRows(
            tx,
            feed +
              ' SELECT to_jsonb(f) FROM filtered f ORDER BY occurred_at DESC,event_type,id LIMIT $5 OFFSET $6',
            [...args, p.limit, p.offset],
          );
          return paged(items, total, p);
        },
        true,
      ),
    );
  });
}
