import express, { type Router } from 'express';
import multer from 'multer';
import { z } from 'zod';
import { randomUUID } from 'node:crypto';
import { type Context, scoped, scope } from './context.js';
import { requirePermission, write, globalScreen } from '../services/access.js';
import { Operation, openPeriod, post } from '../services/ledger.js';
import { receiveStock } from '../services/inventory.js';
import { activateProduct } from '../services/retail.js';
import { debit, credit } from '../domain/money.js';
import { audit } from '../services/ledger.js';
import { normalizeImage, persistImage, removeImage, readImage } from '../services/images.js';
import { scalar, jsonRows, one } from '../db/index.js';
import { uuid, text, optional, cents, page, paged, today } from '../utils/validation.js';
import { ApiError, bad } from '../utils/errors.js';
import { patchRow } from './admin.js';
import { MAX_UPLOAD_BYTES } from '../utils/uploads.js';
const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: MAX_UPLOAD_BYTES, files: 1, fields: 0, parts: 1 },
}).any();
const internalCode = text(64).transform((value) => value.trim());
export function catalogRoutes(r: Router, c: Context): void {
  const sc = scoped(c);
  r.get('/categories', sc, async (req, res) => {
    requirePermission(scope(req), 'productos.ver');
    res.json({ items: await jsonRows(c.pool, 'SELECT to_jsonb(c) FROM categories c ORDER BY name,id') });
  });
  r.post('/categories', sc, async (req, res) => {
    const s = scope(req),
      input = z
        .object({ name: text(120) })
        .strict()
        .parse(req.body);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const id = randomUUID(),
            row = await scalar(
              tx,
              'INSERT INTO categories(id,name) VALUES($1,$2) RETURNING to_jsonb(categories)',
              [id, input.name],
            );
          await audit(tx, s.actor.id, s.store, 'categories.create', 'categories', id);
          return row;
        },
        s,
        'productos.crear',
      ),
    );
  });
  for (const local of [false, true])
    r.get(local ? '/stores/:store_id/products' : '/products', sc, async (req, res) => {
      const s = scope(req);
      requirePermission(s, 'productos.ver');
      const p = page(req.query),
        q = p.q === undefined ? null : `%${p.q}%`,
        args = [q, p.category_id ?? null, p.is_active ?? null],
        where =
          '($1::text IS NULL OR p.sku ILIKE $1 OR p.internal_code ILIKE $1 OR p.barcode ILIKE $1 OR p.name ILIKE $1 OR p.brand ILIKE $1) AND ($2::uuid IS NULL OR p.category_id=$2) AND ($3::boolean IS NULL OR p.is_active=$3)',
        total = await scalar<number>(c.pool, 'SELECT count(*) FROM products p WHERE ' + where, args);
      const projection = local
        ? "to_jsonb(p)||jsonb_build_object('store_id',$6::uuid,'is_configured',sp.product_id IS NOT NULL AND sp.is_active,'store_is_active',sp.is_active,'sale_price_cents',sp.sale_price_cents,'average_cost_cents',sp.average_cost_cents,'stock',COALESCE(sp.stock,0),'min_stock',sp.min_stock,'is_available_web',sp.is_available_web)"
        : 'to_jsonb(p)';
      const sql = `SELECT ${projection} FROM products p ${local ? 'LEFT JOIN store_products sp ON sp.product_id=p.id AND sp.store_id=$6' : ''} WHERE ${where} ORDER BY p.name,p.id LIMIT $4 OFFSET $5`;
      res.json(
        paged(
          await jsonRows(c.pool, sql, [...args, p.limit, p.offset, ...(local ? [s.store] : [])]),
          total,
          p,
        ),
      );
    });
  const productFields = {
    sku: text(64).optional(),
    internal_code: internalCode.nullish(),
    barcode: z.string().trim().min(3).max(64),
    name: text(200).transform((value) => value.trim().toUpperCase()),
    description: optional(z.string()),
    brand: optional(text(200)),
    category_id: optional(uuid),
  };
  r.post('/products', sc, async (req, res) => {
    const s = scope(req),
      input = z.object(productFields).strict().parse(req.body);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const id = randomUUID();
          const row = await scalar(
            tx,
            'INSERT INTO products(id,sku,barcode,name,description,brand,category_id,internal_code) VALUES($1,$2,$3,$4,$5,$6,$7,$8) RETURNING to_jsonb(products)',
            [
              id,
              input.sku ?? input.barcode,
              input.barcode,
              input.name,
              input.description,
              input.brand,
              input.category_id,
              input.internal_code,
            ],
          );
          await audit(tx, s.actor.id, s.store, 'products.create', 'products', id);
          return row;
        },
        s,
        'productos.crear',
      ),
    );
  });
  r.post('/stores/:store_id/products/full', sc, async (req, res) => {
    const s = scope(req),
      store = s.store!;
    const input = z
      .object({
        ...productFields,
        operation_id: uuid,
        purchase_price_cents: cents,
        sale_price_cents: cents,
        initial_stock: z.number().int().min(0).max(2147483647),
        min_stock: z.number().int().min(0).max(2147483647).default(0),
        is_available_web: z.boolean().default(true),
      })
      .strict()
      .parse(req.body);
    // Keep the original fingerprint for clients that did not supply an internal code.
    const { internal_code, ...previousFields } = input;
    const op = new Operation(
      input.operation_id,
      s.actor.id,
      store,
      'products.full',
      internal_code ? { ...previousFields, internal_code } : previousFields,
    );
    const result = await write(
      c.pool,
      s.actor,
      async (tx) => {
        requirePermission(s, 'tienda.gestionar_precios');
        const replay = await op.replay(tx);
        if (replay) return { status: 200, body: { internal_code: replay.sku, ...replay } };
        if (input.initial_stock > 0) await openPeriod(tx, store, today());
        const product = await scalar<Record<string, any>>(
          tx,
          'INSERT INTO products(id,sku,barcode,name,description,brand,category_id,internal_code) VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(barcode) DO UPDATE SET barcode=EXCLUDED.barcode RETURNING to_jsonb(products)',
          [
            randomUUID(),
            input.sku ?? input.barcode,
            input.barcode,
            input.name,
            input.description,
            input.brand,
            input.category_id,
            internal_code,
          ],
        );
        await activateProduct(tx, store, product.id);
        await tx.query(
          'UPDATE store_products SET sale_price_cents=$3,min_stock=$4,is_available_web=$5,average_cost_cents=CASE WHEN stock=0 AND $6::int=0 THEN $7::bigint ELSE average_cost_cents END WHERE store_id=$1 AND product_id=$2',
          [
            store,
            product.id,
            input.sale_price_cents,
            input.min_stock,
            input.is_available_web,
            input.initial_stock,
            input.purchase_price_cents,
          ],
        );
        let entry: string | null = null;
        let movements: unknown[] = [];
        if (input.initial_stock > 0) {
          const received = await receiveStock(
            tx,
            store,
            s.actor.id,
            input.operation_id,
            [
              {
                product_id: product.id,
                quantity: input.initial_stock,
                unit_cost_cents: input.purchase_price_cents,
              },
            ],
            'Stock inicial',
          );
          movements = received.movements;
          entry = await post(tx, {
            store,
            actor: s.actor.id,
            date: today(),
            source: 'COMPRA',
            sourceId: input.operation_id,
            description: 'Stock inicial',
            lines: [
              debit('201', 'Mercaderías', received.total),
              credit('421', 'Cuentas por pagar a proveedores', received.total),
            ],
          });
        }
        const local = await scalar<Record<string, any>>(
          tx,
          'SELECT to_jsonb(sp) FROM store_products sp WHERE store_id=$1 AND product_id=$2',
          [store, product.id],
        );
        const body = {
          ...product,
          product_id: product.id,
          store_product: local,
          operation_id: input.operation_id,
          journal_entry_id: entry,
          movements,
        };
        await op.record(tx, body);
        return { status: 201, body };
      },
      s,
      'productos.crear',
    );
    res.status(result.status).json(result.body);
  });
  r.patch('/products/:product_id', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.product_id),
      input = z
        .object({
          sku: text(64).nullish(),
          internal_code: internalCode.nullish(),
          barcode: z.string().trim().min(3).max(64).optional(),
          name: text(200)
            .transform((value) => value.trim().toUpperCase())
            .optional(),
          description: z.string().nullish(),
          brand: text(200).nullish(),
          category_id: uuid.nullish(),
          is_active: z.boolean().nullish(),
        })
        .strict()
        .parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const row = await patchRow(tx, 'products', id, input, [
            'description',
            'brand',
            'category_id',
            'internal_code',
          ]);
          await audit(tx, s.actor.id, s.store, 'products.update', 'products', id);
          return row;
        },
        s,
        'productos.editar_global',
      ),
    );
  });
  r.patch('/products/:product_id/global-price', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.product_id);
    globalScreen(s.actor, 'sucursales');
    const input = z.object({ price_cents: cents }).strict().parse(req.body);
    res.json(
      await write(c.pool, s.actor, async (tx) => {
        await one(tx, 'SELECT id FROM products WHERE id=$1 FOR UPDATE', [id]);
        const changed = await tx.query(
          'UPDATE store_products SET sale_price_cents=$2 WHERE product_id=$1 RETURNING store_id',
          [id, input.price_cents],
        );
        await audit(tx, s.actor.id, null, 'products.global_price', 'products', id, {
          price_cents: input.price_cents,
          updated_stores: changed.rowCount,
        });
        return { product_id: id, price_cents: input.price_cents, updated_stores: changed.rowCount };
      }),
    );
  });
  r.put('/stores/:store_id/products/:product_id', sc, configureProduct);
  r.patch('/stores/:store_id/products/:product_id', sc, configureProduct);
  async function configureProduct(req: express.Request, res: express.Response) {
    const s = scope(req),
      id = uuid.parse(req.params.product_id),
      input = z
        .object({
          sale_price_cents: cents.optional(),
          min_stock: z.number().int().min(0).max(2147483647).optional(),
          is_available_web: z.boolean().optional(),
          is_active: z.literal(true).optional(),
        })
        .strict()
        .parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await activateProduct(tx, s.store!, id);
          const row = await scalar(
            tx,
            'UPDATE store_products SET sale_price_cents=COALESCE($3,sale_price_cents),min_stock=COALESCE($4,min_stock),is_available_web=COALESCE($5,is_available_web),is_active=TRUE WHERE store_id=$1 AND product_id=$2 RETURNING to_jsonb(store_products)',
            [s.store, id, input.sale_price_cents, input.min_stock, input.is_available_web],
          );
          await audit(tx, s.actor.id, s.store, 'store_products.configure', 'products', id, {
            sale_price_cents: input.sale_price_cents,
          });
          return row;
        },
        s,
        'tienda.gestionar_precios',
      ),
    );
  }
  r.get('/products/:product_id/image', sc, async (req, res) => {
    requirePermission(scope(req), 'productos.ver');
    const id = uuid.parse(req.params.product_id),
      path = await scalar<string | null>(c.pool, 'SELECT image_path FROM products WHERE id=$1', [id]);
    res
      .set('Cache-Control', 'private, no-cache')
      .type('png')
      .send(await readImage(c.config, path));
  });
  r.post(
    '/products/:product_id/image',
    sc,
    (req, _res, next) => {
      requirePermission(scope(req), 'productos.editar_global');
      next();
    },
    (req, res, next) => {
      if (req.is('multipart/form-data')) {
        upload(req, res, (error?: unknown) => {
          if (!error) return next();
          if (error instanceof multer.MulterError && error.code === 'LIMIT_FILE_SIZE')
            return next(
              new ApiError(413, 'invalid_request', 'La imagen no puede superar los 5 MB (5242880 bytes)'),
            );
          return next(bad('Formulario de imagen inválido. Envía un único archivo en image o file'));
        });
      } else express.raw({ type: () => true, limit: MAX_UPLOAD_BYTES })(req, res, next);
    },
    async (req, res) => {
      const s = scope(req),
        id = uuid.parse(req.params.product_id);
      let bytes: Buffer, mime: string;
      if (req.is('multipart/form-data')) {
        const files = req.files as Express.Multer.File[];
        if (
          files?.length !== 1 ||
          !['image', 'file'].includes(files[0]!.fieldname) ||
          Object.keys(req.body ?? {}).length
        )
          throw bad('Usa un único campo image o file');
        bytes = files[0]!.buffer;
        mime = files[0]!.mimetype;
      } else {
        if (!Buffer.isBuffer(req.body)) throw bad('Falta imagen');
        bytes = req.body;
        mime = req.get('Content-Type') ?? '';
      }
      const normalized = await normalizeImage(bytes, mime, true),
        file = await persistImage(c.config, normalized);
      let old: string | null = null;
      try {
        await write(
          c.pool,
          s.actor,
          async (tx) => {
            old = await scalar<string | null>(tx, 'SELECT image_path FROM products WHERE id=$1 FOR UPDATE', [
              id,
            ]);
            await tx.query('UPDATE products SET image_path=$2 WHERE id=$1', [id, file.path]);
            await audit(tx, s.actor.id, s.store, 'products.image', 'products', id, { image_path: file.path });
          },
          s,
          'productos.editar_global',
        );
      } catch (error) {
        await file.remove();
        throw error;
      }
      if (old) {
        const referenced = await scalar<boolean>(
          c.pool,
          'SELECT EXISTS(SELECT 1 FROM products WHERE image_path=$1)',
          [old],
        ).catch(() => true);
        if (!referenced) await removeImage(c.config, old);
      }
      res.json({ product_id: id, image_path: file.path, url: `/api/v2/products/${id}/image` });
    },
  );
}
