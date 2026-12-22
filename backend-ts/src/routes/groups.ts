import express, { type Router } from 'express';
import multer from 'multer';
import { z } from 'zod';
import { type Context, scoped, scope } from './context.js';
import { requirePermission, write } from '../services/access.js';
import { audit } from '../services/ledger.js';
import { jsonRows, one, scalar } from '../db/index.js';
import { bad, missing } from '../utils/errors.js';
import { uuid, text } from '../utils/validation.js';
import { MAX_UPLOAD_BYTES } from '../utils/uploads.js';
import { normalizeImage, persistImage, removeImage, readImage } from '../services/images.js';

const nameInput = z.object({ name: text(120).transform((v) => v.trim()) }).strict();
const edit = 'productos.editar_global';
const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: MAX_UPLOAD_BYTES, files: 1, fields: 0 },
}).single('image');
export function registerGroups(r: Router, c: Context) {
  const sc = scoped(c);
  r.get('/brands', sc, async (req, res) => {
    requirePermission(scope(req), 'productos.ver');
    res.json({
      items: await jsonRows(c.pool, 'SELECT to_jsonb(b) FROM brands b WHERE active ORDER BY name,id'),
    });
  });
  r.post('/brands', sc, async (req, res) => {
    const s = scope(req),
      { name } = nameInput.parse(req.body);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const row = await one(tx, 'INSERT INTO brands(name) VALUES($1) RETURNING *', [name]);
          await audit(tx, s.actor.id, s.store, 'brands.create', 'brands', row.id);
          return row;
        },
        s,
        'productos.crear',
      ),
    );
  });
  for (const [table, column] of [
    ['categories', 'category_id'],
    ['brands', 'brand_id'],
  ] as const) {
    const path = '/' + table + '/:id';
    r.get(path, sc, async (req, res) => {
      requirePermission(scope(req), 'productos.ver');
      res.json(await one(c.pool, `SELECT * FROM ${table} WHERE id=$1`, [uuid.parse(req.params.id)]));
    });
    r.patch(path, sc, async (req, res) => {
      const s = scope(req),
        id = uuid.parse(req.params.id),
        { name } = nameInput.parse(req.body);
      res.json(
        await write(
          c.pool,
          s.actor,
          async (tx) => {
            const row = await one(
              tx,
              `UPDATE ${table} SET name=$2${table === 'brands' ? ',updated_at=now()' : ''} WHERE id=$1 RETURNING *`,
              [id, name],
            );
            if (table === 'brands')
              await tx.query('UPDATE products SET brand=$2 WHERE brand_id=$1', [id, name]);
            await audit(tx, s.actor.id, s.store, table + '.update', table, id);
            return row;
          },
          s,
          edit,
        ),
      );
    });
    r.delete(path, sc, async (req, res) => {
      const s = scope(req),
        id = uuid.parse(req.params.id);
      const old = await write(
        c.pool,
        s.actor,
        async (tx) => {
          const row = await one(tx, `SELECT * FROM ${table} WHERE id=$1 FOR UPDATE`, [id]);
          await tx.query(`UPDATE products SET ${column}=NULL WHERE ${column}=$1`, [id]);
          await tx.query(`DELETE FROM ${table} WHERE id=$1`, [id]);
          await audit(tx, s.actor.id, s.store, table + '.delete', table, id);
          return row.logo_url;
        },
        s,
        edit,
      );
      if (old) await removeImage(c.config, old);
      res.json({ id });
    });
    r.patch(path + '/products', sc, async (req, res) => {
      const s = scope(req),
        id = uuid.parse(req.params.id);
      const { product_ids, assign } = z
        .object({ product_ids: z.array(uuid).min(1).max(1000), assign: z.boolean() })
        .strict()
        .parse(req.body);
      res.json(
        await write(
          c.pool,
          s.actor,
          async (tx) => {
            await one(tx, `SELECT id FROM ${table} WHERE id=$1 FOR UPDATE`, [id]);
            const ids = [...new Set(product_ids)];
            const updated = await tx.query(
              `UPDATE products p SET ${column}=CASE WHEN $3 THEN $1::uuid ELSE NULL END
       WHERE p.id=ANY($2::uuid[]) AND ($3 OR p.${column}=$1)
       AND ($4::uuid IS NULL OR EXISTS(SELECT FROM store_products sp WHERE sp.product_id=p.id AND sp.store_id=$4))`,
              [id, ids, assign, s.store],
            );
            if (updated.rowCount !== ids.length) throw missing();
            await audit(tx, s.actor.id, s.store, table + '.products', table, id, {
              assign,
              product_ids: ids,
            });
            return { updated: ids.length };
          },
          s,
          edit,
        ),
      );
    });
  }
  r.route('/brands/:id/logo')
    .all(sc, (req, _res, next) => {
      requirePermission(scope(req), edit);
      next();
    })
    .post(
      (req, res, next) =>
        req.is('multipart/form-data')
          ? upload(req, res, next)
          : express.raw({ type: () => true, limit: MAX_UPLOAD_BYTES })(req, res, next),
      async (req, res) => {
        const bytes = req.file?.buffer ?? req.body;
        if (!Buffer.isBuffer(bytes)) throw bad('Falta el logo');
        await setLogo(
          req,
          res,
          await normalizeImage(bytes, req.file?.mimetype ?? req.get('Content-Type') ?? '', true, 384),
        );
      },
    )
    .delete(async (req, res) => setLogo(req, res, null));
  async function setLogo(req: express.Request, res: express.Response, bytes: Buffer | null) {
    const s = scope(req),
      id = uuid.parse(req.params.id);
    const file = bytes ? await persistImage(c.config, bytes) : null;
    const old = await write(
      c.pool,
      s.actor,
      async (tx) => {
        const row = await one(tx, 'SELECT logo_url FROM brands WHERE id=$1 FOR UPDATE', [id]);
        await tx.query('UPDATE brands SET logo_url=$2,updated_at=now() WHERE id=$1', [
          id,
          file?.path ?? null,
        ]);
        await audit(tx, s.actor.id, s.store, 'brands.logo', 'brands', id);
        return row.logo_url;
      },
      s,
      edit,
    ).catch(async (err) => {
      await file?.remove();
      throw err;
    });
    if (old) await removeImage(c.config, old);
    res.json({ id, logo_url: file?.path ?? null });
  }
}

// Do not mount the upload directory: private product photos must stay private.
export function publicLogos(app: express.Express, c: Context) {
  app.get('/uploads/products/:name', async (req, res) => {
    const path = await scalar<string | null>(
      c.pool,
      'SELECT (SELECT logo_url FROM brands WHERE active AND logo_url=$1 LIMIT 1)',
      [req.path],
    );
    res
      .set('Cross-Origin-Resource-Policy', 'cross-origin')
      .type('png')
      .send(await readImage(c.config, path));
  });
}
