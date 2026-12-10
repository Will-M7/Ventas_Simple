-- Stop for explicit reconciliation instead of silently discarding existing assignments.
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM user_store_assignments WHERE is_active GROUP BY user_id HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'Hay usuarios con varias sucursales activas. Desasigna las sucursales adicionales antes de aplicar esta migración';
    END IF;
END $$;
CREATE UNIQUE INDEX uq_active_user_single_store ON user_store_assignments(user_id) WHERE is_active = TRUE;
CREATE INDEX audit_action_date_idx ON audit_logs(action, created_at DESC, id);

CREATE OR REPLACE FUNCTION erp_protect_economist() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP<>'DELETE' AND NEW.system_role IN ('SUPER_ADMIN','ECONOMISTA')) OR
       (TG_OP<>'INSERT' AND OLD.system_role IN ('SUPER_ADMIN','ECONOMISTA')) THEN
        PERFORM pg_advisory_xact_lock(72026001);
    END IF;
    IF TG_OP IN ('UPDATE','DELETE') AND OLD.system_role IN ('SUPER_ADMIN','ECONOMISTA') THEN
        IF TG_OP='DELETE' OR (OLD.is_active AND (NOT NEW.is_active OR NEW.system_role IS DISTINCT FROM OLD.system_role)) THEN
            IF OLD.is_active AND NOT EXISTS (SELECT 1 FROM users WHERE system_role=OLD.system_role AND is_active AND id<>OLD.id) THEN
                RAISE EXCEPTION 'Debe quedar al menos un usuario activo de este tipo supremo';
            END IF;
        END IF;
        IF OLD.system_role='ECONOMISTA' THEN
            IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Los economistas se desactivan; no se eliminan'; END IF;
            IF NOT erp_actor_is_economist() OR NEW.id IS DISTINCT FROM OLD.id OR NEW.system_role IS DISTINCT FROM OLD.system_role THEN
                RAISE EXCEPTION 'Solo un economista puede gestionar a sus pares';
            END IF;
            IF NEW.password_hash IS DISTINCT FROM OLD.password_hash AND erp_actor_id() IS DISTINCT FROM OLD.id THEN
                RAISE EXCEPTION 'Solo puedes cambiar tu propia contraseña';
            END IF;
        END IF;
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    IF NEW.system_role='ECONOMISTA' AND (TG_OP='INSERT' OR OLD.system_role<>'ECONOMISTA') THEN
        IF NOT erp_actor_is_economist() AND NOT (
            NOT EXISTS (SELECT 1 FROM users WHERE system_role='ECONOMISTA' AND is_active)
            AND EXISTS (SELECT 1 FROM users WHERE id=erp_actor_id() AND is_active AND system_role='SUPER_ADMIN')
        ) THEN RAISE EXCEPTION 'Solo un economista puede crear a sus pares'; END IF;
    END IF;
    IF TG_OP='UPDATE' AND (NEW.password_hash IS DISTINCT FROM OLD.password_hash OR NEW.system_role IS DISTINCT FROM OLD.system_role OR NEW.is_active IS DISTINCT FROM OLD.is_active) THEN
        NEW.session_version := OLD.session_version + 1;
    END IF;
    RETURN NEW;
END $$;
