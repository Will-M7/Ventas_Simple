-- v2.2: additive governance upgrade; migrations 0001..0004 remain immutable.
CREATE TABLE global_admin_roles (
    id UUID PRIMARY KEY,
    name TEXT UNIQUE NOT NULL CHECK (btrim(name) <> ''),
    screens JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (
        jsonb_typeof(screens) = 'array' AND screens <@ '["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb
    ),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TRIGGER touch_global_admin_roles BEFORE UPDATE ON global_admin_roles
    FOR EACH ROW EXECUTE FUNCTION erp_touch_updated_at();
ALTER TABLE users
    ADD COLUMN is_root_admin BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN global_screens JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (
        jsonb_typeof(global_screens) = 'array' AND global_screens <@ '["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb
    ),
    ADD COLUMN google_sub TEXT UNIQUE NULL,
    ADD COLUMN google_email TEXT UNIQUE NULL,
    ADD COLUMN google_linked_at TIMESTAMPTZ NULL,
    ADD COLUMN global_role_id UUID NULL REFERENCES global_admin_roles(id) ON DELETE SET NULL,
    ADD CONSTRAINT google_link_complete CHECK (
        (google_sub IS NULL AND google_email IS NULL AND google_linked_at IS NULL) OR
        (google_sub IS NOT NULL AND btrim(google_sub) <> '' AND google_email IS NOT NULL AND btrim(google_email) <> '' AND google_linked_at IS NOT NULL)
    );
CREATE UNIQUE INDEX users_google_email_ci ON users(lower(google_email)) WHERE google_email IS NOT NULL;
ALTER TABLE store_roles ADD COLUMN screens JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(screens) = 'array');

CREATE UNIQUE INDEX users_single_root_admin ON users(is_root_admin) WHERE is_root_admin;

-- Retain legacy economist peer management while allowing unified administrators to manage them.
CREATE OR REPLACE FUNCTION erp_protect_economist() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP<>'DELETE' AND NEW.system_role IN ('SUPER_ADMIN','ECONOMISTA')) OR
       (TG_OP<>'INSERT' AND OLD.system_role IN ('SUPER_ADMIN','ECONOMISTA')) THEN
        PERFORM pg_advisory_xact_lock(72026001);
    END IF;
    IF TG_OP IN ('UPDATE','DELETE') AND OLD.is_root_admin THEN
        IF TG_OP='DELETE' THEN RAISE EXCEPTION 'No se puede eliminar al Administrador Principal'; END IF;
        IF NOT NEW.is_active OR NOT NEW.is_root_admin OR NEW.id IS DISTINCT FROM OLD.id
            OR NEW.system_role<>'SUPER_ADMIN' OR NEW.global_role_id IS NOT NULL
            OR NOT NEW.global_screens @> '["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb THEN
            RAISE EXCEPTION 'No se pueden quitar funciones ni desactivar al Administrador Principal';
        END IF;
    END IF;
    IF TG_OP IN ('UPDATE','DELETE') AND OLD.system_role IN ('SUPER_ADMIN','ECONOMISTA') AND OLD.is_active THEN
        IF TG_OP='DELETE' OR NOT NEW.is_active OR NEW.system_role IS DISTINCT FROM OLD.system_role THEN
            IF NOT EXISTS (SELECT 1 FROM users WHERE system_role=OLD.system_role AND is_active AND id<>OLD.id) THEN
                RAISE EXCEPTION 'Debe quedar al menos un usuario activo de este tipo supremo';
            END IF;
        END IF;
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    IF NEW.is_root_admin AND (NEW.system_role<>'SUPER_ADMIN' OR NOT NEW.is_active OR NEW.global_role_id IS NOT NULL
        OR NOT NEW.global_screens @> '["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb) THEN
        RAISE EXCEPTION 'El Administrador Principal requiere todas las funciones globales';
    END IF;
    IF TG_OP='UPDATE' AND (NEW.password_hash IS DISTINCT FROM OLD.password_hash OR NEW.system_role IS DISTINCT FROM OLD.system_role
        OR NEW.is_active IS DISTINCT FROM OLD.is_active OR NEW.global_role_id IS DISTINCT FROM OLD.global_role_id
        OR NEW.global_screens IS DISTINCT FROM OLD.global_screens OR NEW.google_sub IS DISTINCT FROM OLD.google_sub) THEN
        NEW.session_version := OLD.session_version + 1;
    END IF;
    RETURN NEW;
END $$;

-- Preserve existing administrators' access. The oldest active administrator is the founder.
UPDATE users SET global_screens='["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb WHERE system_role='SUPER_ADMIN';
UPDATE users SET global_screens='["finanzas_globales"]'::jsonb WHERE system_role='ECONOMISTA';
UPDATE users SET is_root_admin=TRUE WHERE id=(SELECT id FROM users WHERE system_role='SUPER_ADMIN' AND is_active ORDER BY created_at,id LIMIT 1);

-- Role changes invalidate existing sessions. Deletion fails closed instead of reviving direct grants.
CREATE FUNCTION erp_global_role_changed() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(72026001);
    IF TG_OP='DELETE' THEN
        UPDATE users SET global_screens='[]'::jsonb,global_role_id=NULL WHERE global_role_id=OLD.id;
        RETURN OLD;
    END IF;
    IF NEW.screens IS DISTINCT FROM OLD.screens THEN
        UPDATE users SET session_version=session_version+1 WHERE global_role_id=NEW.id;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER global_role_changed BEFORE UPDATE OR DELETE ON global_admin_roles
    FOR EACH ROW EXECUTE FUNCTION erp_global_role_changed();

CREATE FUNCTION erp_actor_has_global_screen(screen TEXT) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM users u LEFT JOIN global_admin_roles r ON r.id=u.global_role_id
        WHERE u.id=erp_actor_id() AND u.is_active AND (u.is_root_admin
            OR (u.system_role='SUPER_ADMIN' AND COALESCE(r.screens,u.global_screens) ? screen)
            OR (u.system_role='ECONOMISTA' AND screen='finanzas_globales')))
$$;
CREATE OR REPLACE FUNCTION erp_guard_period() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(72026001);
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'No se eliminan períodos contables'; END IF;
    IF TG_OP='UPDATE' AND (OLD.status='CERRADO' OR NEW.store_id IS DISTINCT FROM OLD.store_id
        OR NEW.year_month<>OLD.year_month OR NEW.id<>OLD.id) THEN RAISE EXCEPTION 'Período cerrado o identidad inmutable'; END IF;
    IF NEW.status='CERRADO' AND (NOT erp_actor_has_global_screen('finanzas_globales') OR NEW.closed_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Se requiere la pantalla finanzas_globales para cerrar períodos';
    END IF;
    RETURN NEW;
END $$;
CREATE OR REPLACE FUNCTION erp_guard_journal_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(72026001);
    NEW.posting_txid := txid_current();
    IF EXISTS (SELECT 1 FROM accounting_periods WHERE year_month=to_char(NEW.entry_date,'YYYY-MM') AND status='CERRADO'
        AND (store_id IS NULL OR store_id=NEW.store_id)) THEN RAISE EXCEPTION 'El período contable está cerrado'; END IF;
    IF NEW.source_type='AJUSTE_CONTABLE' AND (NOT erp_actor_has_global_screen('finanzas_globales') OR NEW.created_by IS DISTINCT FROM erp_actor_id()) THEN
        RAISE EXCEPTION 'Los ajustes requieren firma de administrador con finanzas_globales';
    END IF;
    IF NEW.reversal_of_entry_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM journal_entries WHERE id=NEW.reversal_of_entry_id AND store_id=NEW.store_id) THEN
        RAISE EXCEPTION 'Contra-asiento de otra sucursal';
    END IF;
    RETURN NEW;
END $$;
