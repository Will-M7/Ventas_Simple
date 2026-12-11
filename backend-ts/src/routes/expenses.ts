import type { Router } from 'express';
import multer from 'multer';
import { z } from 'zod';
import { randomUUID, createHash } from 'node:crypto';
import { type Context, auth, scoped, scope } from './context.js';
import { requirePermission, scopeFor, write } from '../services/access.js';
import { Operation, openPeriod, post } from '../services/ledger.js';
import { receiveStock } from '../services/inventory.js';
import { cash, cashExpected } from '../services/retail.js';
import { normalizeReceipt, persistReceipt, receiptName, readReceipt } from '../services/receipts.js';
import { MAX_UPLOAD_BYTES } from '../utils/uploads.js';
import { groupItems } from './operations.js';
import { one, rows, scalar, jsonRows } from '../db/index.js';
import { uuid, text, cents, quantity, page, paged, dates, today } from '../utils/validation.js';
import { safeJson } from '../utils/json.js';
import { debit, credit, add, multiply } from '../domain/money.js';
import { bad, conflict } from '../utils/errors.js';

// Multipart carries scalar fields as text and the cart as a JSON-encoded field.
function parseExpenseForm(body: Record<string, unknown>): unknown {
  const input = { ...body };
  if (typeof input.total_cents === 'string' && /^\d+$/.test(input.total_cents))
    input.total_cents = Number(input.total_cents);
  if (typeof input.items === 'string') {
    try {
      input.items = safeJson(input.items);
    } catch {
      throw bad('Ítems JSON inválidos o fuera de rango');
    }
  }
  return input;
}
const fields = {
  operation_id: uuid,
  description: text(2000),
  payment_source: z.enum(['CAJA_CHICA', 'ADMINISTRACION']).default('CAJA_CHICA'),
};
const category = z
  .string()
  .trim()
  .transform((value) =>
    value
      .toUpperCase()
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, ''),
  );
const schema = z.discriminatedUnion('expense_type', [
  z
    .object({
      ...fields,
      expense_type: z.literal('COMPRA_MERCADERIA'),
      description: text(2000).default('Compra de mercadería'),
      category: category.pipe(z.literal('MERCADERIA')).default('MERCADERIA'),
      total_cents: cents.optional(),
      items: z
        .array(z.object({ product_id: uuid, quantity, unit_cost_cents: cents }).strict())
        .min(1)
        .max(1000)
        .transform(groupItems),
    })
    .strict(),
  z
    .object({
      ...fields,
      expense_type: z.literal('GASTO_OPERATIVO'),
      category: category.pipe(
        z.enum(['PASAJES', 'ENVIOS', 'LIMPIEZA', 'ALQUILER', 'AGUA', 'LUZ', 'SERVICIOS', 'OTROS']),
      ),
      total_cents: cents.positive(),
    })
    .strict(),
]);
const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: MAX_UPLOAD_BYTES, files: 1, fields: 8, parts: 9, fieldSize: 256 * 1024 },
  fileFilter: (_req, file, cb) => {
    if (!['image/jpeg', 'image/png', 'image/webp', 'application/pdf'].includes(file.mimetype))
      cb(bad('Comprobante: JPG, PNG, WebP o PDF'));
    else cb(null, true);
  },
}).single('receipt');
const projection = `to_jsonb(e) || jsonb_build_object(
  'items',e.items_json,'receipt_url','/api/v2/receipts/'||regexp_replace(e.receipt_path,'^.*/','')
)`;

export function expenseRoutes(r: Router, c: Context): void {
  const sc = scoped(c),
    base = '/stores/:store_id/expenses';
  r.post(
    base,
    sc,
    (req, _res, next) => {
      requirePermission(scope(req), 'gastos.registrar');
      next();
    },
    (req, res, next) => {
      if (req.is('multipart/form-data')) return upload(req, res, next);
      if (req.is('application/json')) return next();
      return next(bad('Envía JSON o un formulario multipart'));
    },
    async (req, res) => {
      const s = scope(req),
        store = s.store!;
      const input = schema.parse(req.is('multipart/form-data') ? parseExpenseForm(req.body) : req.body);
      const receipt = req.file ? await normalizeReceipt(req.file.buffer, req.file.mimetype) : null;
      const receiptHash = req.file
        ? createHash('sha256').update(req.file.mimetype).update(req.file.buffer).digest('hex')
        : null;
      const op = new Operation(input.operation_id, s.actor.id, store, 'expenses.create', {
        ...input,
        receipt_hash: receiptHash,
      });
      const file = receipt ? await persistReceipt(c.config, receipt) : null;
      let retained = false;
      try {
        const result = await write(
          c.pool,
          s.actor,
          async (tx) => {
            const replay = await op.replay(tx);
            if (replay) return { status: 200, body: { items_json: replay.items, ...replay } };
            await openPeriod(tx, store, today());
            const items = input.expense_type === 'COMPRA_MERCADERIA' ? input.items : [];
            let total = input.expense_type === 'GASTO_OPERATIVO' ? input.total_cents : 0;
            for (const item of items) total = add(total, multiply(item.quantity, item.unit_cost_cents));
            if (total <= 0) throw bad('El gasto debe ser mayor a cero');
            if (input.total_cents !== undefined && input.total_cents !== total)
              throw bad('El total no coincide con los ítems');
            let session: string | null = null;
            if (input.payment_source === 'CAJA_CHICA') {
              const opened = await rows(
                tx,
                "SELECT id FROM cash_sessions WHERE store_id=$1 AND opened_by=$2 AND status='ABIERTA' ORDER BY id FOR UPDATE",
                [store, s.actor.id],
              );
              if (opened[0]) {
                session = opened[0].id;
                const drawer = await cash(tx, store, session!);
                if ((await cashExpected(tx, drawer)) < total) throw conflict('Efectivo insuficiente en caja');
              }
            }
            const id = randomUUID();
            const received = items.length
              ? await receiveStock(tx, store, s.actor.id, id, items, input.description)
              : { movements: [] };
            const body = await scalar<Record<string, any>>(
              tx,
              `INSERT INTO store_expenses(id,store_id,operation_id,expense_type,category,description,total_cents,
                payment_source,cash_session_id,receipt_path,receipt_mime,created_by,items,items_json)
                VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$13) RETURNING to_jsonb(store_expenses)`,
              [
                id,
                store,
                input.operation_id,
                input.expense_type,
                input.category,
                input.description,
                total,
                input.payment_source,
                session,
                file?.path ?? null,
                receipt?.mime ?? null,
                s.actor.id,
                JSON.stringify(items),
              ],
            );
            if (session)
              await tx.query(
                'INSERT INTO cash_movements(id,store_id,cash_session_id,expense_id,amount_cents,created_by) VALUES($1,$2,$3,$4,$5,$6)',
                [randomUUID(), store, session, id, total, s.actor.id],
              );
            body.journal_entry_id = await post(tx, {
              store,
              actor: s.actor.id,
              date: today(),
              source: items.length ? 'COMPRA' : 'GASTO_OPERATIVO',
              sourceId: id,
              description: input.description,
              lines: [
                items.length ? debit('201', 'Mercaderías', total) : debit('659', 'Gasto operativo', total),
                input.payment_source === 'CAJA_CHICA'
                  ? credit('101', 'Efectivo', total)
                  : credit('104', 'Bancos administración', total),
              ],
            });
            body.receipt_url = file ? '/api/v2/receipts/' + file.name : null;
            body.movements = received.movements;
            await op.record(tx, body);
            return { status: 201, body };
          },
          s,
          'gastos.registrar',
        );
        retained = result.status === 201;
        res.status(result.status).json(result.body);
      } finally {
        if (!retained) await file?.remove();
      }
    },
  );
  r.get(base, sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'gastos.ver');
    const p = page(req.query),
      [from, to] = dates(p);
    const args = [s.store, from, to],
      where = 'store_id=$1 AND created_at >= $2 AND created_at < $3';
    const total = await scalar<number>(c.pool, 'SELECT count(*) FROM store_expenses WHERE ' + where, args);
    res.json(
      paged(
        await jsonRows(
          c.pool,
          'SELECT ' +
            projection +
            ' FROM store_expenses e WHERE ' +
            where +
            ' ORDER BY created_at DESC,id DESC LIMIT $4 OFFSET $5',
          [...args, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.get('/receipts/:filename', async (req, res) => {
    const filename = receiptName(req.params.filename);
    const expense = await one(
      c.pool,
      'SELECT store_id,receipt_mime FROM store_expenses WHERE receipt_path=$1',
      ['/uploads/receipts/' + filename],
    );
    const s = await scopeFor(req, c.pool, auth(req), expense.store_id);
    requirePermission(s, 'gastos.ver');
    res
      .set('Cache-Control', 'private, no-store')
      .set('X-Content-Type-Options', 'nosniff')
      .set('Content-Security-Policy', "default-src 'none'; sandbox")
      .set(
        'Content-Disposition',
        `${expense.receipt_mime === 'application/pdf' ? 'attachment' : 'inline'}; filename="${filename}"`,
      )
      .type(expense.receipt_mime)
      .send(await readReceipt(c.config, filename));
  });
}
