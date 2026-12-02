-- Additive v2 operations. The checksum and contents of 0001 remain unchanged.
DROP INDEX cash_sessions_one_open_idx;
CREATE UNIQUE INDEX cash_sessions_one_open_per_cashier_idx
    ON cash_sessions(store_id, opened_by) WHERE status = 'ABIERTA';

-- Card/digital POS sales need an actor, but only cash/mixed payments require a cash session.
ALTER TABLE sales DROP CONSTRAINT sales_check;
ALTER TABLE sales ADD CONSTRAINT sales_pos_actor_check CHECK (channel <> 'POS' OR user_id IS NOT NULL);
ALTER TABLE sales ADD CONSTRAINT sales_cash_session_check
    CHECK (channel <> 'POS' OR payment_method NOT IN ('EFECTIVO','MIXTO') OR cash_session_id IS NOT NULL);
-- A fixed snapshot of the cash portion is essential for MIXTO and immutable after posting.
-- Legacy MIXTO rows have no recoverable cash allocation: fail instead of inventing one.
DO $$ BEGIN
    IF EXISTS(SELECT 1 FROM sales WHERE payment_method='MIXTO') THEN
        RAISE EXCEPTION 'Ventas MIXTO previas requieren conciliación explícita antes de migrar: falta componente histórico de efectivo';
    END IF;
END $$;
ALTER TABLE sales ADD COLUMN cash_amount_cents BIGINT NOT NULL DEFAULT 0
    CHECK (cash_amount_cents >= 0 AND cash_amount_cents <= total_cents);
-- Backfill legacy cash sales before the application starts. Only this migration owner
-- may temporarily disable this one trigger; the application never disables triggers.
ALTER TABLE sales DISABLE TRIGGER guard_sale;
ALTER TABLE sales DISABLE TRIGGER check_sale_cancellation;
UPDATE sales SET cash_amount_cents = total_cents WHERE payment_method = 'EFECTIVO';
ALTER TABLE sales ENABLE TRIGGER guard_sale;
ALTER TABLE sales ENABLE TRIGGER check_sale_cancellation;

CREATE TABLE api_operations (
    operation_id UUID PRIMARY KEY,
    store_id UUID NOT NULL REFERENCES stores(id),
    actor_user_id UUID NOT NULL REFERENCES users(id),
    kind VARCHAR(40) NOT NULL,
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    response JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX api_operations_store_date_idx ON api_operations(store_id, created_at DESC);
CREATE INDEX api_operations_actor_idx ON api_operations(actor_user_id);
CREATE TRIGGER api_operations_append_only BEFORE UPDATE OR DELETE ON api_operations
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();

-- Operational corrections have their own auditable source types. Manual accounting
-- adjustments remain exclusively ECONOMISTA; a cashier never impersonates one.
ALTER TABLE journal_entries DROP CONSTRAINT journal_entries_source_type_check;
ALTER TABLE journal_entries ADD CONSTRAINT journal_entries_source_type_check CHECK
    (source_type IN ('VENTA','COMPRA','GASTO_CAJA','PAGO_PERSONAL','AJUSTE_CONTABLE','AJUSTE_INVENTARIO','ANULACION_VENTA'));
ALTER TABLE journal_entries DROP CONSTRAINT journal_entries_check;
ALTER TABLE journal_entries ADD CONSTRAINT journal_entries_reversal_type_check
    CHECK (reversal_of_entry_id IS NULL OR source_type IN ('AJUSTE_CONTABLE','ANULACION_VENTA'));

CREATE FUNCTION erp_actor_can(target_store UUID, capability TEXT) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM users u WHERE u.id=erp_actor_id() AND u.is_active AND
        (u.system_role='SUPER_ADMIN' OR (u.system_role='NONE' AND EXISTS (
            SELECT 1 FROM user_store_assignments a JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id
            JOIN store_role_permissions p ON p.role_id=r.id WHERE a.user_id=u.id AND a.store_id=target_store
            AND a.is_active AND r.is_active AND p.permission_key=capability))))
$$;

CREATE OR REPLACE FUNCTION erp_protect_economist() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        IF OLD.system_role='ECONOMISTA' THEN RAISE EXCEPTION 'No se puede eliminar al ECONOMISTA'; END IF;
        RETURN OLD;
    END IF;
    IF TG_OP='UPDATE' AND OLD.system_role='ECONOMISTA' THEN
        IF NEW.id IS DISTINCT FROM OLD.id OR NEW.system_role IS DISTINCT FROM OLD.system_role OR NEW.is_active IS DISTINCT FROM OLD.is_active THEN
            RAISE EXCEPTION 'Rol y actividad del ECONOMISTA son inmutables';
        END IF;
        IF NEW.password_hash IS DISTINCT FROM OLD.password_hash AND
            (erp_actor_id() IS DISTINCT FROM OLD.id OR NOT erp_actor_is_economist()) THEN
            RAISE EXCEPTION 'Solo el ECONOMISTA puede cambiar su propia contraseña';
        END IF;
    ELSIF NEW.system_role='ECONOMISTA' THEN
        -- All API writers acquire this lock before row locks. No client-controlled bypass.
        PERFORM pg_advisory_xact_lock(72026001);
        IF NOT erp_actor_is_economist() AND NOT (
            NOT EXISTS (SELECT 1 FROM users WHERE system_role='ECONOMISTA' AND is_active)
            AND EXISTS (SELECT 1 FROM users WHERE id=erp_actor_id() AND is_active AND system_role='SUPER_ADMIN')
        ) THEN RAISE EXCEPTION 'Solo un ECONOMISTA puede crear otro ECONOMISTA'; END IF;
    END IF;
    IF TG_OP='UPDATE' AND (NEW.password_hash IS DISTINCT FROM OLD.password_hash OR
        NEW.system_role IS DISTINCT FROM OLD.system_role OR NEW.is_active IS DISTINCT FROM OLD.is_active) THEN
        NEW.session_version := OLD.session_version + 1;
    END IF;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION erp_guard_journal_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(72026001);
    NEW.posting_txid := txid_current();
    IF EXISTS (SELECT 1 FROM accounting_periods WHERE year_month=to_char(NEW.entry_date,'YYYY-MM')
        AND status='CERRADO' AND (store_id IS NULL OR store_id=NEW.store_id)) THEN
        RAISE EXCEPTION 'El período contable está cerrado';
    END IF;
    IF NEW.source_type='AJUSTE_CONTABLE' AND (NOT erp_actor_is_economist() OR NEW.created_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Los ajustes requieren firma de ECONOMISTA';
    END IF;
    IF NEW.source_type='AJUSTE_INVENTARIO' AND (NOT erp_actor_can(NEW.store_id,'inventario.ajustar') OR NEW.created_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Ajuste de inventario no autorizado';
    END IF;
    IF NEW.source_type='ANULACION_VENTA' AND (NEW.created_by IS DISTINCT FROM erp_actor_id()
        OR NOT erp_actor_can(NEW.store_id,'pos.anular_venta') OR NOT EXISTS (
            SELECT 1 FROM journal_entries original JOIN sales s ON s.id=original.source_id
            WHERE original.id=NEW.reversal_of_entry_id AND original.source_type='VENTA'
            AND s.id=NEW.source_id AND s.store_id=NEW.store_id AND s.status='ANULADA'
        )) THEN RAISE EXCEPTION 'Anulación contable no autorizada'; END IF;
    IF NEW.reversal_of_entry_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM journal_entries WHERE id=NEW.reversal_of_entry_id AND store_id=NEW.store_id
    ) THEN RAISE EXCEPTION 'Contra-asiento de otra sucursal'; END IF;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION erp_check_sale_cancellation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM sale_items i WHERE i.sale_id=NEW.id AND NOT EXISTS (
        SELECT 1 FROM inventory_movements m WHERE m.reference_id=NEW.id AND m.store_id=NEW.store_id
        AND m.product_id=i.product_id AND m.movement_type='ANULACION_VENTA'
        AND m.quantity_delta=i.quantity AND m.unit_cost_cents=i.unit_cost_cents
    )) OR ((NEW.total_cents > 0 OR NEW.total_cost_cents > 0) AND NOT EXISTS (
        SELECT 1 FROM journal_entries reversal JOIN journal_entries original ON original.id=reversal.reversal_of_entry_id
        WHERE original.source_type='VENTA' AND original.source_id=NEW.id AND original.store_id=NEW.store_id
        AND reversal.source_type IN ('AJUSTE_CONTABLE','ANULACION_VENTA') AND reversal.source_id=NEW.id AND reversal.store_id=NEW.store_id
    )) THEN RAISE EXCEPTION 'Anulación requiere reversión Kardex y contra-asiento firmado'; END IF;
    RETURN NULL;
END $$;
CREATE INDEX products_name_search_idx ON products(lower(name) text_pattern_ops);
CREATE INDEX web_orders_store_paid_idx ON web_orders(store_id, paid_at) WHERE paid_at IS NOT NULL;

CREATE FUNCTION erp_protect_last_admin() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.system_role='SUPER_ADMIN' AND OLD.is_active AND (TG_OP='DELETE' OR NOT NEW.is_active OR NEW.system_role<>'SUPER_ADMIN') THEN
        PERFORM pg_advisory_xact_lock(72026001);
        IF NOT EXISTS(SELECT 1 FROM users WHERE id<>OLD.id AND system_role='SUPER_ADMIN' AND is_active) THEN
            RAISE EXCEPTION 'No se puede desactivar al último SUPER_ADMIN activo';
        END IF;
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER protect_last_admin BEFORE UPDATE OR DELETE ON users FOR EACH ROW EXECUTE FUNCTION erp_protect_last_admin();

CREATE OR REPLACE FUNCTION erp_guard_sale() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.status<>'COMPLETADA' THEN RAISE EXCEPTION 'La venta se crea completada'; END IF;
        NEW.posting_txid:=txid_current();
        RETURN NEW;
    END IF;
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'No se eliminan ventas cerradas'; END IF;
    IF OLD.status<>'COMPLETADA' OR NEW.status<>'ANULADA'
        OR (to_jsonb(NEW)-'status') IS DISTINCT FROM (to_jsonb(OLD)-'status') THEN
        RAISE EXCEPTION 'Solo se permite COMPLETADA -> ANULADA sin editar snapshots';
    END IF;
    IF NOT erp_actor_can(OLD.store_id,'pos.anular_venta') THEN
        RAISE EXCEPTION 'Anulación de venta no autorizada';
    END IF;
    RETURN NEW;
END $$;
