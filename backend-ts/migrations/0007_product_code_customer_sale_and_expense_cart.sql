ALTER TABLE products ADD COLUMN internal_code TEXT;
UPDATE products SET internal_code=sku;

-- Preserve existing barcodes. Give records that never had one a unique legacy identifier.
DO $$
DECLARE
    product UUID;
    candidate TEXT;
    suffix BIGINT;
BEGIN
    FOR product IN SELECT id FROM products WHERE barcode IS NULL ORDER BY id LOOP
        candidate := 'LEGACY-' || product;
        suffix := 0;
        WHILE EXISTS (SELECT 1 FROM products WHERE barcode=candidate) LOOP
            suffix := suffix + 1;
            candidate := 'LEGACY-' || product || '-' || suffix;
        END LOOP;
        UPDATE products SET barcode=candidate WHERE id=product;
    END LOOP;
END $$;
ALTER TABLE products
    ALTER COLUMN barcode TYPE TEXT,
    ALTER COLUMN barcode SET NOT NULL;

ALTER TABLE sales
    ADD COLUMN customer_type TEXT NOT NULL DEFAULT 'RAPIDA' CHECK (customer_type IN ('RAPIDA','PERSONA','EMPRESA')),
    ADD COLUMN customer_name TEXT,
    ADD COLUMN customer_doc TEXT,
    ADD COLUMN customer_address TEXT,
    ADD CONSTRAINT sales_customer_name_check CHECK (
        customer_type='RAPIDA' OR (customer_name IS NOT NULL AND btrim(customer_name)<>'')
    ),
    ADD CONSTRAINT sales_company_doc_check CHECK (
        customer_type<>'EMPRESA' OR (customer_doc IS NOT NULL AND customer_doc ~ '^[0-9]{11}$')
    );
CREATE INDEX sales_store_user_date_idx ON sales(store_id,user_id,created_at DESC,id DESC);

ALTER TABLE store_expenses
    ALTER COLUMN receipt_path DROP NOT NULL,
    ALTER COLUMN receipt_mime DROP NOT NULL,
    ADD CONSTRAINT store_expenses_receipt_pair_check CHECK ((receipt_path IS NULL) = (receipt_mime IS NULL)),
    ADD COLUMN items_json JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(items_json)='array');

-- Copy the original immutable detail once under the migrator's exclusive lock.
ALTER TABLE store_expenses DISABLE TRIGGER store_expenses_append_only;
UPDATE store_expenses SET items_json=items WHERE items<>'[]'::jsonb;
ALTER TABLE store_expenses ENABLE TRIGGER store_expenses_append_only;
ALTER TABLE store_expenses ADD CONSTRAINT store_expenses_items_match CHECK (items_json=items);
