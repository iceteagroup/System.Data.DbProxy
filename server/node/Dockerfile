# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# The Node.js DbProxy server.
# Build from the repository root:  docker build -f server/node/Dockerfile -t dbproxy-node .
# Run with the configuration mounted at /etc/dbproxy/dbproxy.json; see docs/SERVER-NODE.md ("Docker").
FROM node:22-bookworm AS build
WORKDIR /opt/dbproxy
COPY server/node/package.json server/node/package-lock.json ./
# The full image has the compilers better-sqlite3 needs when no prebuilt binary matches the platform.
RUN npm ci --omit=dev

FROM node:22-bookworm-slim
WORKDIR /opt/dbproxy
COPY --from=build /opt/dbproxy/node_modules ./node_modules
COPY server/node/package.json ./
COPY server/node/bin ./bin
COPY server/node/src ./src
COPY LICENSE THIRD-PARTY-NOTICES.md ./
USER node
EXPOSE 8080
ENTRYPOINT ["node", "bin/dbproxy-server.js", "--config", "/etc/dbproxy/dbproxy.json", "--host", "0.0.0.0", "--port", "8080"]
