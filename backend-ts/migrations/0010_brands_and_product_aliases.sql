CREATE TABLE brands (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name text NOT NULL CHECK (btrim(name) <> ''),
    logo_url text CHECK (logo_url ~ '^/uploads/products/[0-9a-f-]{36}\.png$'),
    active boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX brands_name_ci ON brands(lower(btrim(name)));
ALTER TABLE products
    ADD COLUMN brand_id uuid REFERENCES brands(id) ON DELETE SET NULL,
    ADD COLUMN search_aliases text[] NOT NULL DEFAULT '{}';
CREATE INDEX products_brand_idx ON products(brand_id);

INSERT INTO brands(name)
SELECT min(btrim(brand)) FROM products WHERE btrim(brand) <> '' GROUP BY lower(btrim(brand));
UPDATE products p SET brand_id=b.id, brand=b.name FROM brands b WHERE lower(btrim(p.brand))=lower(b.name);

-- Keep legacy writers of products.brand compatible with the new foreign key.
CREATE FUNCTION normalize_product_metadata() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.search_aliases := ARRAY(
        SELECT upper(btrim(alias)) FROM unnest(NEW.search_aliases) WITH ORDINALITY AS a(alias,pos)
        WHERE btrim(alias) <> '' AND upper(btrim(alias)) <> upper(btrim(NEW.name))
        GROUP BY upper(btrim(alias)) ORDER BY min(pos)
    );
    IF (TG_OP='INSERT' AND NEW.brand_id IS NULL) OR
       (TG_OP='UPDATE' AND NEW.brand_id IS NOT DISTINCT FROM OLD.brand_id AND NEW.brand IS DISTINCT FROM OLD.brand) THEN
        NEW.brand_id := NULL;
        IF btrim(NEW.brand) <> '' THEN
            INSERT INTO brands(name) VALUES(btrim(NEW.brand)) ON CONFLICT DO NOTHING;
            SELECT id INTO NEW.brand_id FROM brands WHERE lower(btrim(name))=lower(btrim(NEW.brand));
        END IF;
    END IF;
    SELECT name INTO NEW.brand FROM brands WHERE id=NEW.brand_id;
    RETURN NEW;
END $$;
CREATE TRIGGER normalize_product_metadata BEFORE INSERT OR UPDATE OF brand,brand_id,search_aliases,name
    ON products FOR EACH ROW EXECUTE FUNCTION normalize_product_metadata();

CREATE VIEW catalog_products AS
    SELECT p.*, c.name AS category_name, b.name AS brand_name, b.logo_url AS brand_logo_url
    FROM products p LEFT JOIN categories c ON c.id=p.category_id AND c.is_active
    LEFT JOIN brands b ON b.id=p.brand_id AND b.active;
