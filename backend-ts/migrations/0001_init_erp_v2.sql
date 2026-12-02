-- PostgreSQL 15+. UUIDs supplied by the application; timestamps represent instants.
CREATE TABLE stores (
    id UUID PRIMARY KEY,
    code VARCHAR(20) NOT NULL UNIQUE,
    name TEXT NOT NULL CHECK (btrim(name) <> ''),
    address TEXT, phone TEXT,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    receipt_series VARCHAR(10) NOT NULL UNIQUE,
    next_receipt_number BIGINT NOT NULL DEFAULT 1 CHECK (next_receipt_number > 0),
    config JSONB NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(config) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE users (
    id UUID PRIMARY KEY,
    username VARCHAR(60) NOT NULL UNIQUE CHECK (btrim(username) <> ''),
    full_name TEXT NOT NULL,
    password_hash TEXT NOT NULL CHECK (btrim(password_hash) <> ''),
    system_role VARCHAR(20) NOT NULL DEFAULT 'NONE'
        CHECK (system_role IN ('SUPER_ADMIN', 'ECONOMISTA', 'NONE')),
    session_version INTEGER NOT NULL DEFAULT 1 CHECK (session_version > 0),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE permissions (
    key VARCHAR(80) PRIMARY KEY, module VARCHAR(40) NOT NULL, description TEXT NOT NULL
);
INSERT INTO permissions (key, module, description) VALUES
 ('pos.vender', 'pos', 'Registrar ventas'),
 ('pos.aplicar_descuento', 'pos', 'Aplicar descuentos'),
 ('pos.anular_venta', 'pos', 'Anular ventas mediante reversión'),
 ('pos.ver_pedidos_web', 'pos', 'Consultar pedidos web'),
 ('productos.ver', 'productos', 'Consultar catálogo'),
 ('productos.crear', 'productos', 'Crear productos'),
 ('productos.editar_global', 'productos', 'Editar catálogo global'),
 ('tienda.gestionar_precios', 'tienda', 'Gestionar precios de la sucursal'),
 ('inventario.ver', 'inventario', 'Consultar existencias'),
 ('inventario.ingresar_compra', 'inventario', 'Registrar compras'),
 ('inventario.ajustar', 'inventario', 'Ajustar existencias'),
 ('inventario.ver_kardex', 'inventario', 'Consultar Kardex'),
 ('caja.abrir_cerrar', 'caja', 'Abrir y cerrar caja'),
 ('caja.registrar_gasto', 'caja', 'Registrar gastos de caja'),
 ('caja.ver_historial', 'caja', 'Consultar historial de cajas'),
 ('personal.ver', 'personal', 'Consultar personal'),
 ('personal.registrar_pago', 'personal', 'Registrar pagos al personal'),
 ('dashboard.operativo_tienda', 'dashboard', 'Ver operación de la sucursal'),
 ('dashboard.finanzas_tienda', 'dashboard', 'Ver finanzas de la sucursal'),
 ('dashboard.consolidado_global', 'dashboard', 'Ver consolidado global'),
 ('tienda.gestionar_roles', 'tienda', 'Gestionar roles locales'),
 ('tienda.gestionar_usuarios', 'tienda', 'Gestionar asignaciones locales')
ON CONFLICT (key) DO NOTHING;

CREATE TABLE store_roles (
    id UUID PRIMARY KEY,
    store_id UUID NOT NULL REFERENCES stores(id),
    name TEXT NOT NULL, description TEXT,
    default_pay_amount_cents BIGINT NOT NULL DEFAULT 0 CHECK (default_pay_amount_cents >= 0),
    pay_frequency VARCHAR(20) NOT NULL DEFAULT 'MENSUAL'
        CHECK (pay_frequency IN ('DIARIO', 'SEMANAL', 'QUINCENAL', 'MENSUAL')),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (store_id, name), UNIQUE (store_id, id)
);
CREATE TABLE store_role_permissions (
    role_id UUID NOT NULL REFERENCES store_roles(id) ON DELETE CASCADE,
    permission_key VARCHAR(80) NOT NULL REFERENCES permissions(key),
    PRIMARY KEY (role_id, permission_key)
);
CREATE INDEX store_role_permissions_permission_idx ON store_role_permissions(permission_key);
CREATE TABLE user_store_assignments (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    store_id UUID NOT NULL REFERENCES stores(id),
    role_id UUID NOT NULL REFERENCES store_roles(id),
    custom_pay_amount_cents BIGINT CHECK (custom_pay_amount_cents >= 0),
    pay_frequency VARCHAR(20) CHECK (pay_frequency IN ('DIARIO', 'SEMANAL', 'QUINCENAL', 'MENSUAL')),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (user_id, store_id),
    FOREIGN KEY (store_id, role_id) REFERENCES store_roles(store_id, id)
);
CREATE INDEX assignments_store_role_idx ON user_store_assignments(store_id, role_id);
CREATE INDEX assignments_role_idx ON user_store_assignments(role_id);
CREATE TABLE categories (
    id UUID PRIMARY KEY, name TEXT NOT NULL UNIQUE, is_active BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE TABLE products (
    id UUID PRIMARY KEY,
    sku VARCHAR(64) NOT NULL UNIQUE CHECK (btrim(sku) <> ''),
    barcode VARCHAR(64) UNIQUE,
    name TEXT NOT NULL, description TEXT,
    category_id UUID REFERENCES categories(id),
    image_path TEXT, is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX products_category_idx ON products(category_id);
CREATE TABLE store_products (
    store_id UUID NOT NULL REFERENCES stores(id),
    product_id UUID NOT NULL REFERENCES products(id),
    sale_price_cents BIGINT NOT NULL CHECK (sale_price_cents >= 0),
    average_cost_cents BIGINT NOT NULL DEFAULT 0 CHECK (average_cost_cents >= 0),
    stock INTEGER NOT NULL DEFAULT 0 CHECK (stock >= 0),
    min_stock INTEGER NOT NULL DEFAULT 0 CHECK (min_stock >= 0),
    is_available_web BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (store_id, product_id)
);
CREATE INDEX store_products_product_idx ON store_products(product_id);
CREATE TABLE cash_sessions (
    id UUID PRIMARY KEY,
    store_id UUID NOT NULL REFERENCES stores(id),
    opened_by UUID NOT NULL REFERENCES users(id),
    closed_by UUID REFERENCES users(id),
    opening_amount_cents BIGINT NOT NULL CHECK (opening_amount_cents >= 0),
    expected_cash_cents BIGINT NOT NULL DEFAULT 0 CHECK (expected_cash_cents >= 0),
    declared_cash_cents BIGINT CHECK (declared_cash_cents >= 0),
    difference_cents BIGINT,
    status VARCHAR(20) NOT NULL DEFAULT 'ABIERTA' CHECK (status IN ('ABIERTA', 'CERRADA')),
    opened_at TIMESTAMPTZ NOT NULL DEFAULT now(), closed_at TIMESTAMPTZ,
    UNIQUE (store_id, id),
    CHECK ((status = 'ABIERTA' AND closed_at IS NULL AND closed_by IS NULL
            AND declared_cash_cents IS NULL AND difference_cents IS NULL)
        OR (status = 'CERRADA' AND closed_at IS NOT NULL AND closed_by IS NOT NULL
            AND declared_cash_cents IS NOT NULL AND difference_cents IS NOT NULL
            AND difference_cents = declared_cash_cents - expected_cash_cents AND closed_at >= opened_at))
);
CREATE UNIQUE INDEX cash_sessions_one_open_idx ON cash_sessions(store_id) WHERE status = 'ABIERTA';
CREATE INDEX cash_sessions_store_date_idx ON cash_sessions(store_id, opened_at DESC);
CREATE INDEX cash_sessions_opened_by_idx ON cash_sessions(opened_by);
CREATE INDEX cash_sessions_closed_by_idx ON cash_sessions(closed_by);
CREATE TABLE cash_expenses (
    id UUID PRIMARY KEY,
    cash_session_id UUID NOT NULL REFERENCES cash_sessions(id),
    store_id UUID NOT NULL REFERENCES stores(id),
    user_id UUID NOT NULL REFERENCES users(id),
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    category VARCHAR(60) NOT NULL, description TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (store_id, cash_session_id) REFERENCES cash_sessions(store_id, id)
);
CREATE INDEX cash_expenses_session_idx ON cash_expenses(cash_session_id);
CREATE INDEX cash_expenses_store_date_idx ON cash_expenses(store_id, created_at DESC);
CREATE INDEX cash_expenses_user_idx ON cash_expenses(user_id);
CREATE TABLE sales (
    id UUID PRIMARY KEY,
    operation_id UUID NOT NULL UNIQUE,
    operation_hash VARCHAR(64) NOT NULL CHECK (operation_hash ~ '^[0-9a-f]{64}$'),
    store_id UUID NOT NULL REFERENCES stores(id),
    cash_session_id UUID REFERENCES cash_sessions(id),
    user_id UUID REFERENCES users(id),
    channel VARCHAR(10) NOT NULL CHECK (channel IN ('POS', 'WEB')),
    payment_method VARCHAR(20) NOT NULL
        CHECK (payment_method IN ('EFECTIVO', 'YAPE_PLIN', 'TARJETA', 'TRANSFERENCIA', 'MIXTO')),
    receipt_series VARCHAR(10) NOT NULL,
    receipt_number BIGINT NOT NULL CHECK (receipt_number > 0),
    total_cents BIGINT NOT NULL CHECK (total_cents >= 0),
    total_cost_cents BIGINT NOT NULL CHECK (total_cost_cents >= 0),
    status VARCHAR(20) NOT NULL DEFAULT 'COMPLETADA' CHECK (status IN ('COMPLETADA', 'ANULADA')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    posting_txid BIGINT NOT NULL DEFAULT txid_current(),
    UNIQUE (store_id, receipt_series, receipt_number), UNIQUE (store_id, id),
    FOREIGN KEY (store_id, cash_session_id) REFERENCES cash_sessions(store_id, id),
    CHECK (channel <> 'POS' OR (cash_session_id IS NOT NULL AND user_id IS NOT NULL))
);
CREATE INDEX sales_store_date_idx ON sales(store_id, created_at DESC);
CREATE INDEX sales_cash_idx ON sales(cash_session_id);
CREATE INDEX sales_user_idx ON sales(user_id);
CREATE TABLE sale_items (
    id UUID PRIMARY KEY, sale_id UUID NOT NULL REFERENCES sales(id),
    product_id UUID NOT NULL REFERENCES products(id),
    product_sku_snapshot VARCHAR(64) NOT NULL, product_name_snapshot TEXT NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    unit_price_cents BIGINT NOT NULL CHECK (unit_price_cents >= 0),
    unit_cost_cents BIGINT NOT NULL CHECK (unit_cost_cents >= 0),
    subtotal_cents BIGINT NOT NULL CHECK (subtotal_cents >= 0),
    CHECK (subtotal_cents::NUMERIC = unit_price_cents::NUMERIC * quantity),
    UNIQUE (sale_id, product_id)
);
CREATE INDEX sale_items_product_idx ON sale_items(product_id);
CREATE TABLE web_orders (
    id UUID PRIMARY KEY, order_code VARCHAR(30) NOT NULL UNIQUE,
    store_id UUID NOT NULL REFERENCES stores(id),
    customer_name TEXT NOT NULL, customer_phone TEXT NOT NULL, customer_doc TEXT,
    delivery_notes TEXT, payment_provider VARCHAR(30) NOT NULL,
    external_payment_ref VARCHAR(120) UNIQUE,
    total_cents BIGINT NOT NULL CHECK (total_cents >= 0),
    status VARCHAR(25) NOT NULL DEFAULT 'PENDIENTE_PAGO'
        CHECK (status IN ('PENDIENTE_PAGO', 'PAGADO_RESERVADO', 'LISTO_RECOJO', 'ENTREGADO', 'EXPIRADO', 'CANCELADO')),
    sale_id UUID REFERENCES sales(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(), paid_at TIMESTAMPTZ,
    FOREIGN KEY (store_id, sale_id) REFERENCES sales(store_id, id),
    CHECK (status NOT IN ('PAGADO_RESERVADO', 'LISTO_RECOJO', 'ENTREGADO')
           OR (sale_id IS NOT NULL AND paid_at IS NOT NULL))
);
CREATE UNIQUE INDEX web_orders_sale_idx ON web_orders(sale_id) WHERE sale_id IS NOT NULL;
CREATE INDEX web_orders_store_status_idx ON web_orders(store_id, status, created_at DESC);
CREATE TABLE web_order_items (
    id UUID PRIMARY KEY,
    web_order_id UUID NOT NULL REFERENCES web_orders(id) ON DELETE CASCADE,
    product_id UUID NOT NULL REFERENCES products(id), product_name_snapshot TEXT NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    unit_price_cents BIGINT NOT NULL CHECK (unit_price_cents >= 0),
    subtotal_cents BIGINT NOT NULL CHECK (subtotal_cents >= 0),
    CHECK (subtotal_cents::NUMERIC = unit_price_cents::NUMERIC * quantity),
    UNIQUE (web_order_id, product_id)
);
CREATE INDEX web_order_items_product_idx ON web_order_items(product_id);
-- An unpaid web order only contains intent. No stock trigger exists on orders/items.
CREATE TABLE inventory_movements (
    id UUID PRIMARY KEY, operation_id UUID UNIQUE,
    store_id UUID NOT NULL REFERENCES stores(id), product_id UUID NOT NULL REFERENCES products(id),
    user_id UUID REFERENCES users(id),
    movement_type VARCHAR(25) NOT NULL CHECK (movement_type IN
        ('COMPRA', 'VENTA_POS', 'VENTA_WEB', 'AJUSTE_POSITIVO', 'AJUSTE_NEGATIVO', 'ANULACION_VENTA')),
    quantity_delta INTEGER NOT NULL CHECK (quantity_delta <> 0),
    stock_before INTEGER NOT NULL CHECK (stock_before >= 0),
    stock_after INTEGER NOT NULL CHECK (stock_after >= 0),
    unit_cost_cents BIGINT NOT NULL CHECK (unit_cost_cents >= 0),
    reference_id UUID, notes TEXT, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (store_id, product_id) REFERENCES store_products(store_id, product_id),
    CHECK (stock_after::BIGINT = stock_before::BIGINT + quantity_delta),
    CHECK ((movement_type IN ('COMPRA', 'AJUSTE_POSITIVO', 'ANULACION_VENTA') AND quantity_delta > 0)
        OR (movement_type IN ('VENTA_POS', 'VENTA_WEB', 'AJUSTE_NEGATIVO') AND quantity_delta < 0)),
    CHECK (movement_type NOT IN ('VENTA_POS', 'VENTA_WEB', 'ANULACION_VENTA') OR reference_id IS NOT NULL)
);
CREATE INDEX inventory_store_product_date_idx ON inventory_movements(store_id, product_id, created_at DESC);
CREATE INDEX inventory_product_idx ON inventory_movements(product_id);
CREATE INDEX inventory_user_idx ON inventory_movements(user_id);
CREATE INDEX inventory_reference_idx ON inventory_movements(reference_id);
CREATE UNIQUE INDEX inventory_sale_once_idx ON inventory_movements(store_id, reference_id, product_id, movement_type)
    WHERE movement_type IN ('VENTA_POS', 'VENTA_WEB', 'ANULACION_VENTA');
CREATE TABLE staff_payments (
    id UUID PRIMARY KEY, operation_id UUID NOT NULL UNIQUE,
    store_id UUID NOT NULL REFERENCES stores(id), user_id UUID NOT NULL REFERENCES users(id),
    paid_by UUID NOT NULL REFERENCES users(id), amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    period_label VARCHAR(60) NOT NULL,
    payment_method VARCHAR(20) NOT NULL CHECK (payment_method IN ('EFECTIVO', 'YAPE_PLIN', 'TARJETA', 'TRANSFERENCIA', 'MIXTO')),
    notes TEXT, paid_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, store_id) REFERENCES user_store_assignments(user_id, store_id)
);
CREATE INDEX staff_payments_store_date_idx ON staff_payments(store_id, paid_at DESC);
CREATE INDEX staff_payments_user_idx ON staff_payments(user_id);
CREATE INDEX staff_payments_paid_by_idx ON staff_payments(paid_by);
CREATE TABLE accounting_periods (
    id UUID PRIMARY KEY, store_id UUID REFERENCES stores(id),
    year_month VARCHAR(7) NOT NULL CHECK (year_month ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    status VARCHAR(15) NOT NULL DEFAULT 'ABIERTO' CHECK (status IN ('ABIERTO', 'CERRADO')),
    closed_by UUID REFERENCES users(id), closed_at TIMESTAMPTZ,
    UNIQUE (store_id, year_month),
    CHECK ((status = 'ABIERTO' AND closed_by IS NULL AND closed_at IS NULL)
        OR (status = 'CERRADO' AND closed_by IS NOT NULL AND closed_at IS NOT NULL))
);
-- Standard UNIQUE treats NULLs as distinct; global periods also need uniqueness.
CREATE UNIQUE INDEX accounting_periods_global_month_idx ON accounting_periods(year_month) WHERE store_id IS NULL;
CREATE INDEX accounting_periods_closed_by_idx ON accounting_periods(closed_by);
CREATE TABLE journal_entries (
    id UUID PRIMARY KEY, store_id UUID NOT NULL REFERENCES stores(id), entry_date DATE NOT NULL,
    source_type VARCHAR(30) NOT NULL CHECK (source_type IN ('VENTA', 'COMPRA', 'GASTO_CAJA', 'PAGO_PERSONAL', 'AJUSTE_CONTABLE')),
    source_id UUID, description TEXT NOT NULL, created_by UUID REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    posting_txid BIGINT NOT NULL DEFAULT txid_current(),
    reversal_of_entry_id UUID UNIQUE REFERENCES journal_entries(id),
    CHECK (reversal_of_entry_id IS NULL OR source_type = 'AJUSTE_CONTABLE')
);
CREATE INDEX journal_entries_store_date_idx ON journal_entries(store_id, entry_date);
CREATE INDEX journal_entries_creator_idx ON journal_entries(created_by);
CREATE INDEX journal_entries_source_idx ON journal_entries(source_type, source_id);
CREATE UNIQUE INDEX journal_entries_source_once_idx ON journal_entries(source_type, source_id)
    WHERE source_id IS NOT NULL AND source_type <> 'AJUSTE_CONTABLE';
CREATE TABLE journal_lines (
    id UUID PRIMARY KEY, entry_id UUID NOT NULL REFERENCES journal_entries(id) ON DELETE RESTRICT,
    account_code VARCHAR(20) NOT NULL, account_name VARCHAR(80) NOT NULL,
    debit_cents BIGINT NOT NULL DEFAULT 0 CHECK (debit_cents >= 0),
    credit_cents BIGINT NOT NULL DEFAULT 0 CHECK (credit_cents >= 0),
    CHECK ((debit_cents > 0 AND credit_cents = 0) OR (credit_cents > 0 AND debit_cents = 0))
);
CREATE INDEX journal_lines_entry_idx ON journal_lines(entry_id);
CREATE TABLE audit_logs (
    id UUID PRIMARY KEY, actor_user_id UUID REFERENCES users(id), store_id UUID REFERENCES stores(id),
    action VARCHAR(80) NOT NULL, target_table VARCHAR(50) NOT NULL, target_id UUID,
    details JSONB NOT NULL DEFAULT '{}', created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX audit_store_date_idx ON audit_logs(store_id, created_at DESC);
CREATE INDEX audit_actor_idx ON audit_logs(actor_user_id);
CREATE INDEX audit_target_idx ON audit_logs(target_table, target_id);

-- Context is transaction-local and set only by the trusted server after authentication.
-- The runtime database role must NOT own tables or have DDL/TRUNCATE privileges.
CREATE FUNCTION erp_actor_id() RETURNS UUID LANGUAGE sql STABLE AS $$
    SELECT NULLIF(current_setting('app.actor_user_id', true), '')::UUID
$$;
CREATE FUNCTION erp_actor_is_economist() RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM users WHERE id = erp_actor_id() AND is_active AND system_role = 'ECONOMISTA')
$$;
CREATE FUNCTION erp_protect_economist() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.system_role = 'ECONOMISTA' THEN RAISE EXCEPTION 'No se puede eliminar al ECONOMISTA'; END IF;
        RETURN OLD;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.system_role = 'ECONOMISTA' THEN
        IF NEW.id IS DISTINCT FROM OLD.id OR NEW.system_role IS DISTINCT FROM OLD.system_role OR NEW.is_active IS DISTINCT FROM OLD.is_active THEN
            RAISE EXCEPTION 'Rol y actividad del ECONOMISTA son inmutables';
        END IF;
        IF NEW.password_hash IS DISTINCT FROM OLD.password_hash
            AND (erp_actor_id() IS DISTINCT FROM OLD.id OR NOT erp_actor_is_economist()) THEN
            RAISE EXCEPTION 'Solo el ECONOMISTA puede cambiar su propia contraseña';
        END IF;
    ELSIF NEW.system_role = 'ECONOMISTA' AND NOT erp_actor_is_economist() THEN
        RAISE EXCEPTION 'Solo un ECONOMISTA puede crear otro ECONOMISTA';
    END IF;
    IF TG_OP = 'UPDATE' AND (NEW.password_hash IS DISTINCT FROM OLD.password_hash
        OR NEW.system_role IS DISTINCT FROM OLD.system_role OR NEW.is_active IS DISTINCT FROM OLD.is_active) THEN
        NEW.session_version := OLD.session_version + 1;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER protect_economist BEFORE INSERT OR UPDATE OR DELETE ON users
    FOR EACH ROW EXECUTE FUNCTION erp_protect_economist();

CREATE FUNCTION erp_reject_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION '% es append-only: % rechazado', TG_TABLE_NAME, TG_OP; END $$;
CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();
CREATE TRIGGER journal_lines_append_only BEFORE UPDATE OR DELETE ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();
CREATE TRIGGER audit_logs_append_only BEFORE UPDATE OR DELETE ON audit_logs
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();
CREATE TRIGGER inventory_append_only BEFORE UPDATE OR DELETE ON inventory_movements
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();

CREATE FUNCTION erp_guard_period() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Same lock as postings: a close cannot race an entry in the affected month.
    PERFORM pg_advisory_xact_lock(72026001);
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'No se eliminan períodos contables'; END IF;
    IF TG_OP = 'UPDATE' AND (OLD.status = 'CERRADO'
        OR NEW.store_id IS DISTINCT FROM OLD.store_id OR NEW.year_month <> OLD.year_month
        OR NEW.id <> OLD.id) THEN RAISE EXCEPTION 'Período cerrado o identidad inmutable'; END IF;
    IF NEW.status = 'CERRADO' AND (NOT erp_actor_is_economist() OR NEW.closed_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Solo un ECONOMISTA puede cerrar períodos';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_period BEFORE INSERT OR UPDATE OR DELETE ON accounting_periods
    FOR EACH ROW EXECUTE FUNCTION erp_guard_period();

CREATE FUNCTION erp_guard_journal_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(72026001);
    NEW.posting_txid := txid_current();
    IF EXISTS (SELECT 1 FROM accounting_periods WHERE year_month = to_char(NEW.entry_date, 'YYYY-MM')
        AND status = 'CERRADO' AND (store_id IS NULL OR store_id = NEW.store_id)) THEN
        RAISE EXCEPTION 'El período contable está cerrado';
    END IF;
    IF NEW.source_type = 'AJUSTE_CONTABLE' AND (NOT erp_actor_is_economist() OR NEW.created_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Los ajustes requieren firma de ECONOMISTA';
    END IF;
    IF NEW.reversal_of_entry_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM journal_entries WHERE id = NEW.reversal_of_entry_id AND store_id = NEW.store_id
    ) THEN RAISE EXCEPTION 'Contra-asiento de otra sucursal'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_journal_entry BEFORE INSERT ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION erp_guard_journal_entry();
CREATE FUNCTION erp_guard_journal_line() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM journal_entries WHERE id = NEW.entry_id AND posting_txid = txid_current()) THEN
        RAISE EXCEPTION 'No se agregan líneas a un asiento ya confirmado';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_journal_line BEFORE INSERT ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION erp_guard_journal_line();
CREATE FUNCTION erp_check_journal_balance() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE entry UUID; original UUID; n BIGINT; debit NUMERIC; credit NUMERIC;
BEGIN
    IF TG_TABLE_NAME = 'journal_entries' THEN entry := NEW.id; ELSE entry := NEW.entry_id; END IF;
    SELECT count(*), COALESCE(sum(debit_cents), 0), COALESCE(sum(credit_cents), 0)
        INTO n, debit, credit FROM journal_lines WHERE entry_id = entry;
    IF n < 2 OR debit <> credit THEN RAISE EXCEPTION 'Asiento incompleto o desbalanceado'; END IF;
    SELECT reversal_of_entry_id INTO original FROM journal_entries WHERE id = entry;
    IF original IS NOT NULL AND EXISTS (
        SELECT account_code FROM journal_lines WHERE entry_id IN (entry, original)
        GROUP BY account_code
        HAVING sum(CASE WHEN entry_id = entry THEN debit_cents ELSE -credit_cents END) <> 0
            OR sum(CASE WHEN entry_id = entry THEN credit_cents ELSE -debit_cents END) <> 0
    ) THEN RAISE EXCEPTION 'Contra-asiento no revierte exactamente el original'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER check_entry_balance AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION erp_check_journal_balance();
CREATE CONSTRAINT TRIGGER check_line_balance AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION erp_check_journal_balance();

CREATE FUNCTION erp_guard_sale() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'COMPLETADA' THEN RAISE EXCEPTION 'La venta se crea completada'; END IF;
        NEW.posting_txid := txid_current();
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'No se eliminan ventas cerradas'; END IF;
    IF OLD.status <> 'COMPLETADA' OR NEW.status <> 'ANULADA'
        OR (to_jsonb(NEW) - 'status') IS DISTINCT FROM (to_jsonb(OLD) - 'status') THEN
        RAISE EXCEPTION 'Solo se permite COMPLETADA -> ANULADA sin editar snapshots';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_sale BEFORE INSERT OR UPDATE OR DELETE ON sales
    FOR EACH ROW EXECUTE FUNCTION erp_guard_sale();
CREATE FUNCTION erp_guard_sale_item() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN RAISE EXCEPTION 'Snapshots de venta inmutables'; END IF;
    IF NOT EXISTS (SELECT 1 FROM sales s JOIN store_products sp ON sp.store_id = s.store_id
        AND sp.product_id = NEW.product_id WHERE s.id = NEW.sale_id
        AND s.posting_txid = txid_current() AND s.status = 'COMPLETADA') THEN
        RAISE EXCEPTION 'Venta ya confirmada o producto ajeno a sucursal';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_sale_item BEFORE INSERT OR UPDATE OR DELETE ON sale_items
    FOR EACH ROW EXECUTE FUNCTION erp_guard_sale_item();
CREATE FUNCTION erp_check_sale_totals() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE sale UUID; amount BIGINT; cost BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'sales' THEN sale := NEW.id; ELSE sale := NEW.sale_id; END IF;
    SELECT total_cents, total_cost_cents INTO amount, cost FROM sales WHERE id = sale;
    IF NOT EXISTS (SELECT 1 FROM sale_items WHERE sale_id = sale) OR
        (SELECT sum(subtotal_cents) <> amount OR sum(unit_cost_cents::NUMERIC * quantity) <> cost
         FROM sale_items WHERE sale_id = sale) THEN RAISE EXCEPTION 'Totales de venta inconsistentes'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER check_sale_totals AFTER INSERT ON sales
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION erp_check_sale_totals();
CREATE CONSTRAINT TRIGGER check_sale_item_totals AFTER INSERT ON sale_items
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION erp_check_sale_totals();

-- Inserting a movement is the ONLY supported stock mutation. Locks serialize writers
-- per product and validate before/after against the actual stock.
CREATE FUNCTION erp_apply_inventory() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE current_stock INTEGER;
BEGIN
    SELECT stock INTO current_stock FROM store_products WHERE store_id = NEW.store_id AND product_id = NEW.product_id FOR UPDATE;
    IF NOT FOUND OR current_stock <> NEW.stock_before THEN RAISE EXCEPTION 'Stock anterior inconsistente'; END IF;
    IF NEW.movement_type IN ('VENTA_POS', 'VENTA_WEB', 'ANULACION_VENTA') AND NOT EXISTS (
        SELECT 1 FROM sales s JOIN sale_items i ON i.sale_id = s.id
        WHERE s.id = NEW.reference_id AND s.store_id = NEW.store_id AND i.product_id = NEW.product_id
          AND i.unit_cost_cents = NEW.unit_cost_cents AND
          ((NEW.movement_type = 'ANULACION_VENTA' AND s.status = 'ANULADA' AND NEW.quantity_delta = i.quantity)
           OR (NEW.movement_type = 'VENTA_' || s.channel AND s.status = 'COMPLETADA'
               AND s.posting_txid = txid_current() AND NEW.quantity_delta = -i.quantity))
    ) THEN RAISE EXCEPTION 'Movimiento de venta inconsistente'; END IF;
    UPDATE store_products SET stock = NEW.stock_after WHERE store_id = NEW.store_id AND product_id = NEW.product_id;
    RETURN NEW;
END $$;
CREATE TRIGGER apply_inventory BEFORE INSERT ON inventory_movements
    FOR EACH ROW EXECUTE FUNCTION erp_apply_inventory();
CREATE FUNCTION erp_check_sale_cancellation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM sale_items i WHERE i.sale_id = NEW.id AND NOT EXISTS (
            SELECT 1 FROM inventory_movements m WHERE m.reference_id = NEW.id AND m.store_id = NEW.store_id
            AND m.product_id = i.product_id AND m.movement_type = 'ANULACION_VENTA'
            AND m.quantity_delta = i.quantity AND m.unit_cost_cents = i.unit_cost_cents)
    ) OR NOT EXISTS (
        SELECT 1 FROM journal_entries reversal JOIN journal_entries original ON original.id = reversal.reversal_of_entry_id
        WHERE original.source_type = 'VENTA' AND original.source_id = NEW.id AND original.store_id = NEW.store_id
          AND reversal.source_type = 'AJUSTE_CONTABLE' AND reversal.source_id = NEW.id AND reversal.store_id = NEW.store_id
    ) THEN RAISE EXCEPTION 'Anulación requiere reversión Kardex y contra-asiento firmado'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER check_sale_cancellation AFTER UPDATE ON sales
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION erp_check_sale_cancellation();

CREATE FUNCTION erp_touch_updated_at() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN NEW.updated_at := now(); RETURN NEW; END $$;
CREATE TRIGGER touch_stores BEFORE UPDATE ON stores FOR EACH ROW EXECUTE FUNCTION erp_touch_updated_at();
CREATE TRIGGER touch_users BEFORE UPDATE ON users FOR EACH ROW EXECUTE FUNCTION erp_touch_updated_at();
CREATE TRIGGER touch_products BEFORE UPDATE ON products FOR EACH ROW EXECUTE FUNCTION erp_touch_updated_at();
