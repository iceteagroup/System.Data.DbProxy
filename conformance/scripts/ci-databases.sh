#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Starts the conformance databases as Docker containers (CI runners; start-local-dbs.sh is the local equivalent) and
# creates the databases and users conformance/conformance.json expects, on 127.0.0.1:5432 / 3306 / 1433.
set -euo pipefail
PASSWORD="${DBPROXY_TEST_PASSWORD:-DbProxy_Test_2026!}"
DATABASES="${DBPROXY_DATABASES_TO_CREATE:-dbproxy_test dbproxy_java dbproxy_node}"

docker run -d --name dbproxy-pg -p 127.0.0.1:5432:5432 -e POSTGRES_PASSWORD="$PASSWORD" postgres:16 >/dev/null
docker run -d --name dbproxy-maria -p 127.0.0.1:3306:3306 -e MARIADB_ROOT_PASSWORD="$PASSWORD" mariadb:10.11 \
  --character-set-server=utf8mb4 --collation-server=utf8mb4_general_ci >/dev/null
docker run -d --name dbproxy-mssql -p 127.0.0.1:1433:1433 -e ACCEPT_EULA=Y -e "MSSQL_SA_PASSWORD=$PASSWORD" \
  -e MSSQL_PID=Developer mcr.microsoft.com/mssql/server:2022-latest >/dev/null

wait_for() { # name, command (over TCP, so the images' temporary initialisation servers do not count)
  for _ in $(seq 1 120); do if eval "$2" >/dev/null 2>&1; then echo "$1 ready"; return 0; fi; sleep 2; done
  echo "$1 NOT ready" >&2; docker logs "$3" 2>&1 | tail -20 >&2; return 1
}
PSQL="docker exec -e PGPASSWORD=$PASSWORD dbproxy-pg psql -h 127.0.0.1 -U postgres"
MARIA="docker exec dbproxy-maria mariadb -h 127.0.0.1 -uroot -p$PASSWORD"
SQLCMD="docker exec dbproxy-mssql /opt/mssql-tools18/bin/sqlcmd -S localhost -U sa -P $PASSWORD -C"
wait_for postgres "$PSQL -tc 'select 1'" dbproxy-pg
wait_for mariadb "$MARIA -e 'select 1'" dbproxy-maria
wait_for sqlserver "$SQLCMD -Q 'select 1'" dbproxy-mssql

for DB in $DATABASES; do
  $PSQL -tc "select 1 from pg_database where datname='$DB'" | grep -q 1 || $PSQL -c "create database $DB" >/dev/null
  $SQLCMD -Q "if db_id('$DB') is null create database $DB" >/dev/null
done
$MARIA -e "
  CREATE USER IF NOT EXISTS 'dbproxy'@'%' IDENTIFIED BY '$PASSWORD';
  $(for DB in $DATABASES; do echo "CREATE DATABASE IF NOT EXISTS $DB;"; done)
  GRANT ALL ON *.* TO 'dbproxy'@'%' WITH GRANT OPTION; FLUSH PRIVILEGES;"
echo "databases created: $DATABASES"
