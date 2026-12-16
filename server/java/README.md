# DbProxy Java server

The DbProxy protocol for Java 21 (JDBC): a standalone HTTPS server and a Jakarta Servlet filter, with server hooks
and numbered requests. Maven coordinates `com.iceteagroup:dbproxy-server:1.0.0-preview.2`. Build, configuration,
embedding, Docker, TLS, hooks and the conformance status are described in
[docs/SERVER-JAVA.md](../../docs/SERVER-JAVA.md).

```bash
mvn -q package                     # target/dbproxy-server-1.0.0-preview.2-standalone.jar
java -jar target/dbproxy-server-1.0.0-preview.2-standalone.jar --config dbproxy.json
```

Databases: SQLite, PostgreSQL, SQL Server, MySQL/MariaDB and Oracle. The Oracle JDBC driver (ojdbc11, thin, Oracle Free
Use Terms and Conditions) is bundled in the standalone jar and the Docker image.

MySQL/MariaDB targets need MariaDB Connector/J (LGPL-2.1), which the standalone jar and the Docker image do not
bundle: put `mariadb-java-client.jar` next to the standalone jar (the build copies one to `target/` for local runs).
