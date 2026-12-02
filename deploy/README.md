# Despliegue Ubuntu · ERP v2

Estos son ejemplos para revisión, no una instalación aplicada. El orden y checklist general están en el [README raíz](../README.md). Ejecuta cada comando sobre la base/entorno elegido explícitamente; no uses datos productivos en las pruebas.

## Servicios

Instala Node >=22 en una ruta estable (los ejemplos usan `/usr/bin/node`). Prepara releases completos con `backend-ts/` y `web-storefront/`, cada uno con `npm ci` y `npm run build`. Conserva `backend-ts/migrations/` junto al servidor compilado: se lee al arrancar. El frontend necesita `NEXT_PUBLIC_API_BASE_URL` correcto **durante** el build.

Adapta `systemd/sistematienda.service.example` y `systemd/storefront.service.example`: rutas, usuario/grupo `tienda`, puertos y directorio persistente de imágenes. El usuario debe existir. Crea `/etc/retail-erp` y `/var/lib/retail-erp/uploads` con propietarios/permisos restringidos. El backend lee `/etc/retail-erp/backend.env`, fuera del repositorio; establece allí `UPLOAD_DIR=/var/lib/retail-erp/uploads`, conexiones, secretos y bootstrap inicial. El proceso tiene que poder escribir imágenes. La tienda no necesita el archivo de secretos del backend.

Publica mediante reverse proxy HTTPS, conservando rutas `/api/v2`, `/api/public/v1` y `/health` hacia 3001 y la aplicación Next hacia 3000. No expongas directamente PostgreSQL. Android/Desktop deben apuntar al origen de API; el navegador de la tienda también debe alcanzar su API pública. Configura sus orígenes CORS exactos. Los servicios de ejemplo escuchan en loopback; el backend cuenta la IP del proxy para su rate limit, no la IP afirmada por cabeceras reenviadas.

## Propietario y runtime PostgreSQL

El usuario inicial de la imagen oficial es un administrador de PostgreSQL. No es el usuario runtime de producción. Con una cuenta administradora y una **base ERP nueva**, aprovisiona roles separados sin privilegios elevados:

```sql
CREATE ROLE erp_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE erp_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
-- Dentro de la base ERP elegida:
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA erp AUTHORIZATION erp_owner;
```

Asigna contraseñas distintas de forma interactiva con `\password erp_owner` y `\password erp_runtime` desde psql, evitando valores en historial o scripts versionados. Concede CONNECT a ambos en la base elegida y configura sus URLs con el mismo `options=-c search_path=erp,public`; codifica correctamente ese parámetro y la contraseña en la URL. El runtime no debe ser miembro de `erp_owner` ni dueño de tablas/esquema/base.

1. Configura `DATABASE_URL` como runtime y `MIGRATION_DATABASE_URL` como owner, ambas con el mismo esquema e instancia/base. Completa también los secretos requeridos por la configuración.
2. Ejecuta `cd backend-ts && npm run migrate` antes de iniciar el servicio. Solo esa conexión puede crear/verificar las tablas e historiales.
3. Conecta a esa misma base como owner y ejecuta `deploy/postgresql/runtime-grants.sql`. Está limitado al esquema `erp`; si usas otro, revisa y adapta cada referencia antes de ejecutarlo. **No concede privilegios automáticamente a futuras tablas**: repite los grants tras futuras migraciones.
4. Arranca el backend y comprueba `/health`, bootstrap/login y una operación de prueba. El servidor vuelve a verificar migraciones al iniciar usando `MIGRATION_DATABASE_URL`; por eso la versión actual todavía necesita acceso a la credencial DDL al arrancar. Separar roles no elimina esa credencial del proceso: restringe el archivo y el acceso al servicio. No se ha cambiado ese diseño de arranque en esta consolidación.

El script no concede CREATE, TRUNCATE, TRIGGER, propiedad, membresía ni escritura sobre historiales. Las tablas de negocio reciben DML y los triggers conservan sus validaciones de inmutabilidad, stock y partida doble. No uses `GRANT ALL` indiscriminadamente al runtime.

## Backups y restauración

Usa una cuenta de backup apropiada y un `.pgpass` privado o un gestor de secretos; no pongas contraseñas literales en comandos guardados. Mantén ventanas consistentes entre base e imágenes: detén escrituras mientras coordinas el dump y la copia de `UPLOAD_DIR`.

```bash
# PGHOST/PGPORT/PGUSER/PGDATABASE y autenticación elegidos explícitamente.
pg_dump --format=custom --file=/ruta/privada/erp.dump
# Copiar UPLOAD_DIR y registrar checksums junto al dump.
# En otra base vacía, creada solo para el ensayo:
pg_restore --exit-on-error --single-transaction --dbname=erp_restore /ruta/privada/erp.dump
```

Para backups completos incluye roles/globales por un procedimiento administrador separado (`pg_dumpall --globals-only`) y protégelos como secretos. El dump debe corresponder a una versión PostgreSQL compatible; restaura a igual versión mayor o una superior admitida, no asumas que un dump de 18 restaura en 16. Verifica imágenes, historiales de migración, balances, inventario, login y health sobre el restore antes de considerar útil el respaldo.

Copia los respaldos cifrados fuera del disco/servidor, define retención y supervisa restauraciones periódicas. El volumen Docker no es un backup. No se configuraron servicios, proxy, backups programados ni un servidor productivo desde este repositorio.
