-- Repair old absolute references only when they point at a managed product file.
-- Preserve the filename and refuse unknown formats rather than silently discarding photos.
UPDATE products
SET image_path = regexp_replace(image_path, '^https?://[^/?#]+', '', 'i')
WHERE image_path ~* '^https?://[^/?#]+/uploads/products/[0-9a-f-]{36}\.png$';

ALTER TABLE products ADD CONSTRAINT product_image_relative_path
    CHECK (image_path IS NULL OR
           image_path ~ '^/uploads/products/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\.png$');
