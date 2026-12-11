ALTER TABLE products ADD COLUMN brand TEXT;
ALTER TABLE store_products ADD COLUMN is_active BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE journal_entries DROP CONSTRAINT journal_entries_source_type_check;
ALTER TABLE journal_entries ADD CONSTRAINT journal_entries_source_type_check CHECK (
    source_type IN ('VENTA','COMPRA','GASTO_CAJA','PAGO_PERSONAL','AJUSTE_CONTABLE',
        'AJUSTE_INVENTARIO','ANULACION_VENTA','GASTO_OPERATIVO')
);
-- Movements already have a composite FK to store_products; retain and activate those links.
UPDATE store_products sp SET is_active=TRUE WHERE EXISTS (
    SELECT 1 FROM inventory_movements m WHERE m.store_id=sp.store_id AND m.product_id=sp.product_id
);

UPDATE store_roles r SET screens=(
    SELECT COALESCE(jsonb_agg(DISTINCT CASE WHEN screen IN ('inventario','catalogo_precios')
        THEN 'inventario_catalogo' WHEN screen='compras' THEN 'gastos' ELSE screen END),'[]'::jsonb)
    FROM jsonb_array_elements_text(r.screens) AS previous(screen)
) WHERE screens ?| ARRAY['inventario','catalogo_precios','compras'];

INSERT INTO permissions(key,module,description) VALUES
    ('gastos.ver','gastos','Ver gastos y comprobantes'),
    ('gastos.registrar','gastos','Registrar gastos con comprobante');

CREATE TABLE store_expenses (
    id UUID PRIMARY KEY,
    store_id UUID NOT NULL REFERENCES stores(id),
    operation_id UUID NOT NULL UNIQUE,
    expense_type TEXT NOT NULL CHECK (expense_type IN ('COMPRA_MERCADERIA','GASTO_OPERATIVO')),
    category TEXT NOT NULL CHECK (btrim(category) <> ''),
    description TEXT NOT NULL CHECK (btrim(description) <> ''),
    total_cents BIGINT NOT NULL CHECK (total_cents > 0),
    payment_source TEXT NOT NULL DEFAULT 'CAJA_CHICA' CHECK (payment_source IN ('CAJA_CHICA','ADMINISTRACION')),
    cash_session_id UUID REFERENCES cash_sessions(id),
    receipt_path TEXT NOT NULL CHECK (receipt_path ~ '^/uploads/receipts/[0-9a-f-]{36}\.(png|pdf)$'),
    receipt_mime TEXT NOT NULL CHECK (receipt_mime IN ('image/png','application/pdf')),
    created_by UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    items JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(items)='array'),
    UNIQUE (store_id,id),
    FOREIGN KEY (store_id,cash_session_id) REFERENCES cash_sessions(store_id,id),
    CHECK (cash_session_id IS NULL OR payment_source='CAJA_CHICA')
);
CREATE INDEX store_expenses_store_date_idx ON store_expenses(store_id,created_at DESC,id);
CREATE INDEX store_expenses_creator_idx ON store_expenses(created_by);
CREATE INDEX store_expenses_session_idx ON store_expenses(cash_session_id);
CREATE UNIQUE INDEX store_expenses_receipt_idx ON store_expenses(receipt_path);

-- Only the new receipt-backed expenses enter this ledger. Legacy cash_expenses remain separate.
CREATE TABLE cash_movements (
    id UUID PRIMARY KEY,
    store_id UUID NOT NULL REFERENCES stores(id),
    cash_session_id UUID NOT NULL REFERENCES cash_sessions(id),
    expense_id UUID NOT NULL UNIQUE REFERENCES store_expenses(id),
    movement_type TEXT NOT NULL DEFAULT 'SALIDA' CHECK (movement_type='SALIDA'),
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    created_by UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (store_id,cash_session_id) REFERENCES cash_sessions(store_id,id),
    FOREIGN KEY (store_id,expense_id) REFERENCES store_expenses(store_id,id)
);
CREATE INDEX cash_movements_session_idx ON cash_movements(cash_session_id);
CREATE TRIGGER store_expenses_append_only BEFORE UPDATE OR DELETE ON store_expenses
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();
CREATE TRIGGER cash_movements_append_only BEFORE UPDATE OR DELETE ON cash_movements
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();
