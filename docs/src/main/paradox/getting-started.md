<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Getting Started

## Dependencies

@@dependency [Maven,sbt,Gradle] {
  group=org.apache.pekko
  artifact=pekko-persistence-r2dbc_$scala.binary.version$
  version=$project.version$
}

This plugin depends on Pekko $pekko.version$ or later, and note that it is important that all `pekko-*` 
dependencies are in the same version, so it is recommended to depend on them explicitly to avoid problems 
with transient dependencies causing an unlucky mix of versions.

The plugin is published for Scala 2.13.

## Enabling

To enable the plugins to be used by default, add the following line to your Pekko `application.conf`:

```
pekko.persistence.journal.plugin = "pekko.persistence.r2dbc.journal"
pekko.persistence.snapshot-store.plugin = "pekko.persistence.r2dbc.snapshot"
pekko.persistence.state.plugin = "pekko.persistence.r2dbc.state"
```

More information in:

* @ref:[journal](journal.md)
* @ref:[snapshot store](snapshots.md)
* @ref:[durable state store](durable-state-store.md)
* @ref:[queries](query.md)

## Local testing

The database can be run in Docker. Here's a sample docker compose file:

Postgres:
: @@snip [docker-compose.yml](/docker/docker-compose-postgres.yml)

Yugabyte:
: @@snip [docker-compose.yml](/docker/docker-compose-yugabyte.yml)

Start with:

Postgres:
: ```
docker compose -f docker/docker-compose-postgres.yml up --wait
```

Yugabyte:
: ```
docker compose -f docker/docker-compose-yugabyte.yml up
```

<a id="schema"></a>
### Creating the schema

Tables and indexes:

Postgres:
: @@snip [create_tables.sql](/ddl-scripts/create_tables_postgres.sql)

Postgres JSONB:
: @@snip [create_tables.sql](/ddl-scripts/create_tables_postgres_jsonb.sql)

Yugabyte:
: @@snip [create_tables.sql](/ddl-scripts/create_tables_yugabyte.sql)

The DDL scripts can be run in Docker. For PostgreSQL, wait for Compose to report the database as healthy before applying the schema:

Postgres:
: ```
docker compose -f docker/docker-compose-postgres.yml exec -T postgres-db \
  psql -U postgres -v ON_ERROR_STOP=1 < ddl-scripts/create_tables_postgres.sql
```

For JSONB payloads, use `ddl-scripts/create_tables_postgres_jsonb.sql` instead.

Yugabyte:
: ```
docker exec -i yb-tserver-n1 /home/yugabyte/bin/ysqlsh -h yb-tserver-n1 -t < ddl-scripts/create_tables_yugabyte.sql
```

### MySQL

The plugin sets the `connectionTimeZone` option of the MySQL driver to `UTC` and `forceConnectionTimeZoneToSession` to
`true`, both with the `driver = "mysql"` setting and with a `url` such as `r2dbc:mysql://...`, also when the `url`
wraps the driver, as `r2dbc:pool:mysql://...` or `r2dbc:proxy:mysql://...` do, so that timestamps are
stored and read correctly whatever the time zone of the server is, including the local hour that is repeated when
daylight saving time ends. The database session therefore uses the UTC time zone, and SQL that runs on the plugin's
connections, for example in a `ChangeHandler` of durable state, sees `NOW()` and `TIMESTAMP` values in UTC.

The `url` or a `connection-factory-options-customizer` can override these options, but timestamps are then only stored
correctly if the connection time zone is also the session time zone and has no daylight saving time. The plugin logs a
warning if `forceConnectionTimeZoneToSession` is not enabled and `connectionTimeZone` is not `SERVER`. This is meant for
upgrading from earlier versions, see the @ref:[migration guide](migration-guides.md#mysql-time-zone-in-2-0-0).

### MariaDB

MariaDB 10.11 or later is supported.

The MariaDB R2DBC driver is not included as a dependency of the plugin, add it to your build:

@@dependency [Maven,sbt,Gradle] {
  group=org.mariadb
  artifact=r2dbc-mariadb
  version=$r2dbc-mariadb.version$
}

Enable it with:

@@snip [application.conf](/docs/src/test/resources/application-mariadb.conf) { #connection-settings }

The MariaDB dialect requires `use-app-timestamp` and `db-timestamp-monotonic-increasing`, since MariaDB has no
transaction timestamp like Postgres.

The `mariadb` dialect must be used with the MariaDB driver, and the MariaDB driver with the `mariadb` dialect.

The driver is also recognized in a `url` that wraps it, such as `r2dbc:pool:mariadb://...` or
`r2dbc:proxy:mariadb://...`.

The driver doesn't support `java.time.Instant`, so the plugin binds and reads timestamps as `LocalDateTime` in UTC, and
sets the `timezone` option of the driver to UTC so that the database session uses the UTC time zone. The plugin fails to
start if the connection `url` or a `connection-factory-options-customizer` sets another `timezone`.

The `ssl` settings are passed to the driver as its own options. `mode` can be `require` (encryption without
certificate verification), `verify-ca` or `verify-full`, which is used when `mode` is empty. `root-cert`, `cert`, `key`
and `password` are passed as the `serverSslCert`, `clientSslCert`, `clientSslKey` and `clientSslPassword` options of the
driver.

A database for local testing can be run in Docker:

@@snip [docker-compose.yml](/docker/docker-compose-mariadb.yml)

```
docker compose -f docker/docker-compose-mariadb.yml up --wait
```

MariaDB uses the same tables and indexes as MySQL:

@@snip [create_tables.sql](/ddl-scripts/create_tables_mysql.sql)

The ddl script can be run in Docker with:

```
docker exec -i docker-mariadb-db-1 mariadb --user=root --password=root --database=mysql < ddl-scripts/create_tables_mysql.sql
```

<a id="oracle"></a>
### Oracle

Oracle Database 23ai or later is supported.

The Oracle R2DBC driver is not included as a dependency of the plugin, add it to your build:

@@dependency [Maven,sbt,Gradle] {
  group=com.oracle.database.r2dbc
  artifact=oracle-r2dbc
  version=$oracle-r2dbc.version$
}

The driver depends on the Oracle JDBC driver `com.oracle.database.jdbc:ojdbc11`, which is licensed under the
[Oracle Free Use Terms and Conditions](https://www.oracle.com/downloads/licenses/oracle-free-license.html) rather than
the Apache License. Check that its license is acceptable for your use.

Enable it with:

@@snip [application.conf](/docs/src/test/resources/application-oracle.conf) { #connection-settings }

The Oracle dialect requires `use-app-timestamp` and `db-timestamp-monotonic-increasing`, since Oracle has no
transaction timestamp like Postgres.

A database for local testing can be run in Docker:

@@snip [docker-compose.yml](/docker/docker-compose-oracle.yml)

```
docker compose -f docker/docker-compose-oracle.yml up --wait
```

Tables and indexes:

@@snip [create_tables.sql](/ddl-scripts/create_tables_oracle.sql)

The ddl script can be run in Docker with:

```
docker exec -i docker-oracle-db-1 sqlplus -s pekko/pekko@//localhost/FREEPDB1 < ddl-scripts/create_tables_oracle.sql
```

Oracle stores empty strings and empty byte arrays as `NULL`. The entity type, serializer manifest, writer and payload
columns are therefore nullable, and the plugin reads `NULL` in those columns back as empty values. Your own queries of
these tables, for example with `R2dbcSession`, get `NULL` for them. Events, snapshots and durable state are stored in
`BLOB` columns, a `JSONB` payload column type is not supported and fails at startup, and tags are stored as a JSON
array in a `CLOB` column.

<a id="h2"></a>
### H2

[H2](https://h2database.com) runs in the same JVM process as the application, as an in-memory database or with a
database file. It is useful for tests and small applications that run on a single node. A database file can't be
shared by several JVMs.

The H2 database and its R2DBC driver are not included as dependencies of the plugin, add them to your build:

@@dependency [Maven,sbt,Gradle] {
  group1=com.h2database
  artifact1=h2
  version1=$h2.version$
  group2=io.r2dbc
  artifact2=r2dbc-h2
  version2=$r2dbc-h2.version$
}

Enable it with:

@@snip [application.conf](/docs/src/test/resources/application-h2.conf) { #connection-settings }

Each plugin creates its tables and indexes when it is first used, with the schema and table names of its own
configuration, so no schema scripts are needed. This includes the tables of `state.custom-table` and plugins with a
@ref:[runtime plugin configuration](config.md#plugin-configuration-at-runtime). The tables are not created when the
connection is configured with a `url`. Since a table is created on the first use of its plugin, tools that read the
tables directly before that, rather than through the plugins, have to create them first.

Additional DDL or DML for the tables of a plugin, for example for the columns of
@ref:[additional columns](durable-state-store.md#storing-query-representation), can be added with `h2.additional-init`
in the configuration of the `journal`, `snapshot` or `state` plugin. It runs once when the plugin starts, after the
plugin has created its tables, and must be idempotent since a file database keeps the tables:

@@snip [H2AdditionalInitForSchemaSpec.scala](/core/src/test/scala/org/apache/pekko/persistence/r2dbc/internal/H2AdditionalInitForSchemaSpec.scala) { #additionalColumn }

The `h2` settings in the reference configuration:

@@snip [reference.conf](/core/src/main/resources/reference.conf) { #connection-settings-h2 }

The H2 dialect stores events, snapshots and durable state in `BYTEA` columns, the `JSONB` payload column type is not
supported. The `connection-factory-options-customizer` is not supported with H2.

### Dropping the schema

@@@ warning

The PostgreSQL and Yugabyte examples below use the same script. It also drops the default
@ref:[R2DBC Projection](projection.md) offset and management tables, if present. Recreating those tables does not
restore saved offsets or pause settings. Projections can reprocess data that is still available from their source.

@@@

Postgres:
: @@snip [drop_tables.sql](/ddl-scripts/drop_tables_postgres.sql)

Yugabyte:
: @@snip [drop_tables.sql](/ddl-scripts/drop_tables_postgres.sql)
