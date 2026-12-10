import type { Router } from 'express';
import { z } from 'zod';
import { randomUUID } from 'node:crypto';
import { auth, type Context } from './context.js';
import { globalScreen, write } from '../services/access.js';
import { requireElevation } from '../services/auth.js';
import { audit } from '../services/ledger.js';
import { jsonRows, scalar } from '../db/index.js';
import { globalScreens } from '../domain/screens.js';
import { text, uuid } from '../utils/validation.js';

export function globalRoleRoutes(r: Router, c: Context): void {
  r.use('/global-roles', (req, _res, next) => {
    globalScreen(auth(req), 'usuarios');
    requireElevation(c.config, auth(req), req.get('X-Elevation-Token'));
    next();
  });
  r.get('/global-roles', async (_req, res) => {
    res.json({
      items: await jsonRows(c.pool, 'SELECT to_jsonb(r) FROM global_admin_roles r ORDER BY name,id'),
    });
  });
  r.post('/global-roles', async (req, res) => {
    const a = auth(req),
      input = z
        .object({ name: text(120), screens: globalScreens.default([]) })
        .strict()
        .parse(req.body);
    res.status(201).json(
      await write(c.pool, a, async (tx) => {
        const id = randomUUID();
        const role = await scalar(
          tx,
          'INSERT INTO global_admin_roles(id,name,screens) VALUES($1,$2,$3) RETURNING to_jsonb(global_admin_roles)',
          [id, input.name, JSON.stringify(input.screens)],
        );
        await audit(tx, a.id, null, 'global_roles.create', 'global_admin_roles', id, input);
        return role;
      }),
    );
  });
  r.patch('/global-roles/:role_id', async (req, res) => {
    const a = auth(req),
      id = uuid.parse(req.params.role_id);
    const input = z
      .object({ name: text(120).optional(), screens: globalScreens.optional() })
      .strict()
      .parse(req.body);
    res.json(
      await write(c.pool, a, async (tx) => {
        const role = await scalar(
          tx,
          'UPDATE global_admin_roles SET name=COALESCE($2,name),screens=COALESCE($3::jsonb,screens) WHERE id=$1 RETURNING to_jsonb(global_admin_roles)',
          [id, input.name ?? null, input.screens ? JSON.stringify(input.screens) : null],
        );
        await audit(tx, a.id, null, 'global_roles.update', 'global_admin_roles', id, input);
        return role;
      }),
    );
  });
  r.delete('/global-roles/:role_id', async (req, res) => {
    const a = auth(req),
      id = uuid.parse(req.params.role_id);
    res.json(
      await write(c.pool, a, async (tx) => {
        await scalar(tx, 'DELETE FROM global_admin_roles WHERE id=$1 RETURNING id', [id]);
        await audit(tx, a.id, null, 'global_roles.delete', 'global_admin_roles', id);
        return { id, deleted: true };
      }),
    );
  });
}
