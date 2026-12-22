# dbproxy-server

The Node.js service of [DbProxy](https://github.com/iceteagroup/System.Data.DbProxy): it receives the ADO.NET
operations sent by the .NET provider `IceTeaGroup.DbProxy-NT` (desktop, mobile and browser/WebAssembly .NET) over HTTPS and runs
them on SQLite, PostgreSQL, SQL Server, MySQL/MariaDB or Oracle, returning the same values, types and errors as the
databases' own .NET drivers. **Preview release.**

```bash
npx dbproxy-server@preview --config dbproxy.json   # standalone
```

```js
import express from 'express';
import { dbproxy } from 'dbproxy-server/express';   // or 'dbproxy-server/fastify', or createServer from 'dbproxy-server'
```

Targets hold no credentials: each client logs in with its own database user, over TLS. Requires Node.js 22 or later.
A ready-to-run Docker image is `ghcr.io/iceteagroup/dbproxy-node`.

* Documentation: https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/SERVER-NODE.md
* Security model: https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/SECURITY.md

Schema data taken from the reference .NET drivers is listed in THIRD-PARTY-NOTICES.md.

Created by Gianluca Pivato (Ice Tea Group), developed together with Claude (Anthropic's AI model). Copyright (c) Ice Tea Group LLC, MIT license.
