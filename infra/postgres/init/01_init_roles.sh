#!/bin/sh
set -eu

psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname "$POSTGRES_DB" \
  -v migrator_user="$SOMNISENSE_MIGRATOR_USER" \
  -v migrator_pwd="$SOMNISENSE_MIGRATOR_PASSWORD" \
  -v app_user="$SOMNISENSE_APP_USER" \
  -v app_pwd="$SOMNISENSE_APP_PASSWORD" \
  -v target_db="$POSTGRES_DB" <<'EOSQL'
SELECT format(
    'CREATE ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD %L',
    :'migrator_user', :'migrator_pwd'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'migrator_user')
\gexec

SELECT format(
    'CREATE ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD %L',
    :'app_user', :'app_pwd'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user')
\gexec

SELECT format('REVOKE CREATE ON SCHEMA public FROM PUBLIC') \gexec
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'target_db') \gexec
SELECT format('ALTER DATABASE %I OWNER TO %I', :'target_db', :'migrator_user') \gexec
SELECT format('ALTER SCHEMA public OWNER TO %I', :'migrator_user') \gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I, %I', :'target_db', :'migrator_user', :'app_user') \gexec
SELECT format('GRANT USAGE, CREATE ON SCHEMA public TO %I', :'migrator_user') \gexec
SELECT format('GRANT USAGE ON SCHEMA public TO %I', :'app_user') \gexec
EOSQL
