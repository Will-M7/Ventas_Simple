import { z } from 'zod';
export const metadata = {
  brand_id: z.string().uuid().nullish(),
  search_aliases: z.array(z.string().trim().max(200)).optional(),
};

// Both public and private searches operate on catalog_products. Never project
// the private array into the public response.
export function productSearch(param: '$1' | '$2', internal = false) {
  return `(${param}::text IS NULL OR p.sku ILIKE ${param} OR p.barcode ILIKE ${param}
    OR p.name ILIKE ${param} OR p.brand_name ILIKE ${param} OR p.category_name ILIKE ${param}
    ${internal ? 'OR p.internal_code ILIKE ' + param : ''}
    OR EXISTS (SELECT FROM unnest(p.search_aliases) a WHERE a ILIKE ${param}))`;
}
