# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.
#
# DbProxy server (Java), standalone, listening on 0.0.0.0:8080.
#
#   docker build -t dbproxy-java server/java          (published as ghcr.io/iceteagroup/dbproxy-java)
#   docker run -p 8080:8080 -v "$PWD/dbproxy.json:/etc/dbproxy/dbproxy.json:ro" dbproxy-java
#
# The configuration (/etc/dbproxy/dbproxy.json) is described in docs/SERVER-JAVA.md; "listen" is overridden by the
# --host/--port arguments below. Requests must arrive over TLS: configure "tls" (mount the certificate files too) or put
# the container behind a TLS-terminating reverse proxy listed in "trustedProxies".
#
# MySQL/MariaDB targets need MariaDB Connector/J (LGPL-2.1), which this image does NOT contain. Add it by mounting the
# driver jar at /opt/dbproxy/mariadb-java-client.jar (the server jar's manifest refers to that file):
#   -v "$PWD/mariadb-java-client-3.5.11.jar:/opt/dbproxy/mariadb-java-client.jar:ro"

# Java bytecode is the same on every platform: build once on the build machine's own platform.
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml LICENSE THIRD-PARTY-NOTICES.md ./
COPY src ./src
RUN mvn -B -q package -DskipTests \
 && cp target/dbproxy-server-*-standalone.jar /tmp/dbproxy-server.jar

FROM eclipse-temurin:21-jre
LABEL org.opencontainers.image.title="DbProxy server (Java)" \
      org.opencontainers.image.vendor="Ice Tea Group LLC" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.source="https://github.com/iceteagroup/System.Data.DbProxy"
RUN groupadd --system dbproxy \
 && useradd --system --gid dbproxy --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin dbproxy \
 && mkdir -p /opt/dbproxy /etc/dbproxy
COPY --from=build /tmp/dbproxy-server.jar /opt/dbproxy/dbproxy-server.jar
USER dbproxy
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/dbproxy/dbproxy-server.jar", "--config", "/etc/dbproxy/dbproxy.json", "--host", "0.0.0.0", "--port", "8080"]
