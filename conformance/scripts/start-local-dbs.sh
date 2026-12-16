#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Starts the databases used by the conformance suite on a Linux dev box / CI runner.
# Idempotent: services already running are left alone.
#   PostgreSQL 16  -> 127.0.0.1:5432  (local binaries, data in $DBPROXY_DATA/pg)
#   MariaDB        -> 127.0.0.1:3306  (local mariadbd, data in $DBPROXY_DATA/maria)
#   SQL Server     -> 127.0.0.1:1433  (docker image mcr.microsoft.com/mssql/server:2022-latest)
#   Oracle Free    -> 127.0.0.1:1521  (docker image gvenzl/oracle-free:23-slim-faststart, service FREEPDB1; one user,
#                                      i.e. schema, per database name)
# SQLite needs no server.
set -u
PASSWORD="${DBPROXY_TEST_PASSWORD:-DbProxy_Test_2026!}"
DATA="${DBPROXY_DATA:-/var/lib}"
LOG="${DBPROXY_LOG:-/tmp/dbproxy-dbs}"
# Databases to create on each server: the default one plus one per server implementation under test.
DATABASES="${DBPROXY_DATABASES_TO_CREATE:-dbproxy_test dbproxy_java dbproxy_node dbproxy_perf}"
mkdir -p "$LOG"

wait_for() { # name, command
  for i in $(seq 1 60); do if eval "$2" >/dev/null 2>&1; then echo "$1 ready"; return 0; fi; sleep 1; done
  echo "$1 NOT ready"; return 1
}

# ---- PostgreSQL ----
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1)
if [ -n "$PGBIN" ]; then
  PGDATA="$DATA/dbproxy-pg/data"
  if [ ! -f "$PGDATA/PG_VERSION" ]; then
    id postgres >/dev/null 2>&1 || useradd -r postgres
    mkdir -p "$DATA/dbproxy-pg" && chown postgres "$DATA/dbproxy-pg"
    printf '%s\n' "$PASSWORD" > "$DATA/dbproxy-pg/pw" && chown postgres "$DATA/dbproxy-pg/pw"
    su postgres -c "$PGBIN/initdb -D $PGDATA -U postgres --auth=scram-sha-256 --pwfile=$DATA/dbproxy-pg/pw -E UTF8 --locale=C.UTF-8" > "$LOG/initdb.log" 2>&1
    rm -f "$DATA/dbproxy-pg/pw"
  fi
  if ! su postgres -c "$PGBIN/pg_ctl -D $PGDATA status" >/dev/null 2>&1; then
    rm -f "$PGDATA/postmaster.pid"
    su postgres -c "$PGBIN/pg_ctl -D $PGDATA -l $DATA/dbproxy-pg/pg.log -o '-p 5432 -k /tmp' start" >/dev/null
  fi
  wait_for postgres "PGPASSWORD='$PASSWORD' psql -h 127.0.0.1 -U postgres -tc 'select 1'"
  for DB in $DATABASES; do
    PGPASSWORD="$PASSWORD" psql -h 127.0.0.1 -U postgres -tc "select 1 from pg_database where datname='$DB'" | grep -q 1 \
      || PGPASSWORD="$PASSWORD" psql -h 127.0.0.1 -U postgres -c "create database $DB" >/dev/null
  done
else
  echo "postgres: binaries not found (skipped)"
fi

# ---- MariaDB ----
if command -v mariadbd >/dev/null; then
  MDATA="$DATA/dbproxy-maria"
  mkdir -p "$MDATA" /run/mysqld && chown mysql:mysql "$MDATA" /run/mysqld
  [ -d "$MDATA/mysql" ] || mariadb-install-db --user=mysql --datadir="$MDATA" > "$LOG/maria-init.log" 2>&1
  if ! mariadb-admin --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then
    nohup mariadbd --user=mysql --datadir="$MDATA" --port=3306 --bind-address=127.0.0.1 \
      --socket=/run/mysqld/mysqld.sock > "$LOG/mariadb.log" 2>&1 &
  fi
  wait_for mariadb "mariadb-admin --socket=/run/mysqld/mysqld.sock ping"
  mariadb -uroot --socket=/run/mysqld/mysqld.sock -e "
    CREATE USER IF NOT EXISTS 'dbproxy'@'%' IDENTIFIED BY '$PASSWORD';
    CREATE USER IF NOT EXISTS 'dbproxy'@'localhost' IDENTIFIED BY '$PASSWORD';
    $(for DB in $DATABASES; do echo "CREATE DATABASE IF NOT EXISTS $DB;"; done)
    GRANT ALL ON *.* TO 'dbproxy'@'%' WITH GRANT OPTION;
    GRANT ALL ON *.* TO 'dbproxy'@'localhost' WITH GRANT OPTION; FLUSH PRIVILEGES;"
else
  echo "mariadb: mariadbd not found (skipped)"
fi

# ---- SQL Server (docker) ----
if command -v docker >/dev/null; then
  if ! docker info >/dev/null 2>&1 && command -v dockerd >/dev/null; then
    nohup dockerd > "$LOG/dockerd.log" 2>&1 &
    wait_for dockerd "docker info"
  fi
  if docker info >/dev/null 2>&1; then
    if ! docker ps --format '{{.Names}}' | grep -qx dbproxy-mssql; then
      docker start dbproxy-mssql >/dev/null 2>&1 || docker run -d --name dbproxy-mssql --network host \
        -e ACCEPT_EULA=Y -e "MSSQL_SA_PASSWORD=$PASSWORD" -e MSSQL_PID=Developer \
        mcr.microsoft.com/mssql/server:2022-latest >/dev/null
    fi
    SQLCMD="docker exec dbproxy-mssql /opt/mssql-tools18/bin/sqlcmd -S localhost -U sa -P $PASSWORD -C"
    wait_for sqlserver "$SQLCMD -Q 'select 1'"
    for DB in $DATABASES; do $SQLCMD -Q "if db_id('$DB') is null create database $DB" >/dev/null; done

    # ---- Oracle Free (docker) ----
    if ! docker ps --format '{{.Names}}' | grep -qx dbproxy-oracle; then
      docker start dbproxy-oracle >/dev/null 2>&1 || docker run -d --name dbproxy-oracle -p 127.0.0.1:1521:1521 \
        -e "ORACLE_PASSWORD=$PASSWORD" gvenzl/oracle-free:23-slim-faststart >/dev/null
    fi
    SQLPLUS="docker exec -i dbproxy-oracle sqlplus -s -L system/$PASSWORD@//127.0.0.1:1521/FREEPDB1"
    if wait_for oracle "echo 'select 1 from dual;' | $SQLPLUS"; then
      for DB in $DATABASES; do
        printf '%s\n' "WHENEVER SQLERROR EXIT FAILURE" \
          "DECLARE n NUMBER; BEGIN SELECT COUNT(*) INTO n FROM dba_users WHERE username = UPPER('$DB'); IF n = 0 THEN EXECUTE IMMEDIATE 'CREATE USER $DB IDENTIFIED BY \"$PASSWORD\" DEFAULT TABLESPACE USERS QUOTA UNLIMITED ON USERS'; END IF; END;" \
          "/" "GRANT CREATE SESSION, SELECT ANY DICTIONARY, DB_DEVELOPER_ROLE TO $DB;" "EXIT" | $SQLPLUS >/dev/null
      done
    fi
  else
    echo "sqlserver: docker daemon unavailable (skipped)"
  fi
fi
