-- Ejecutar DESPUES de migrar, como propietario DDL, dentro de la base elegida.
-- Esquema dedicado: erp. Rol existente: erp_runtime. Adaptar antes de ejecutar.
BEGIN;
GRANT CONNECT ON DATABASE :"DBNAME" TO erp_runtime;
REVOKE ALL ON SCHEMA erp FROM erp_runtime;
GRANT USAGE ON SCHEMA erp TO erp_runtime;
REVOKE ALL ON ALL TABLES IN SCHEMA erp FROM erp_runtime;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA erp FROM erp_runtime;
DO $grants$
DECLARE item record;
BEGIN
  FOR item IN
    SELECT tablename FROM pg_tables WHERE schemaname='erp'
      AND tablename NOT IN ('erp_ts_migrations','_sqlx_migrations')
  LOOP
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE erp.%I TO erp_runtime',item.tablename);
  END LOOP;
END
$grants$;
GRANT SELECT ON erp.erp_ts_migrations, erp._sqlx_migrations TO erp_runtime;
COMMIT;
