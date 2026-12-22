CREATE TABLE google_auth_settings (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    enabled BOOLEAN NOT NULL,
    client_id TEXT NOT NULL CHECK (length(client_id) BETWEEN 1 AND 255),
    android_client_id TEXT,
    updated_by UUID NOT NULL REFERENCES users(id),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Keep the historical assignment rows for payroll and audit references.
UPDATE user_store_assignments a SET is_active=false
FROM users u WHERE a.user_id=u.id AND u.system_role<>'NONE' AND a.is_active;

CREATE FUNCTION erp_check_store_collaborator() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.is_active AND NOT EXISTS (
        SELECT 1 FROM users WHERE id=NEW.user_id AND system_role='NONE' FOR UPDATE
    ) THEN RAISE EXCEPTION 'Solo un colaborador puede tener una sucursal'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER check_store_collaborator BEFORE INSERT OR UPDATE ON user_store_assignments
    FOR EACH ROW EXECUTE FUNCTION erp_check_store_collaborator();

CREATE FUNCTION erp_guard_global_assignment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.system_role='SUPER_ADMIN' AND OLD.id=erp_actor_id() AND
        (NOT NEW.is_active OR NEW.system_role<>'SUPER_ADMIN' OR
         NEW.global_role_id IS DISTINCT FROM OLD.global_role_id OR NEW.global_screens IS DISTINCT FROM OLD.global_screens)
    THEN RAISE EXCEPTION 'No puedes desactivar ni modificar tu propio acceso de administrador'; END IF;
    IF NEW.system_role<>'NONE' AND EXISTS (
        SELECT 1 FROM user_store_assignments WHERE user_id=NEW.id AND is_active
    ) THEN RAISE EXCEPTION 'Quita la asignación de sucursal antes de cambiar el rol'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_global_assignment BEFORE UPDATE OF system_role,is_active,global_role_id,global_screens ON users
    FOR EACH ROW EXECUTE FUNCTION erp_guard_global_assignment();
