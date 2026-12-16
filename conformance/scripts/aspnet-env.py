#!/usr/bin/env python3
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

"""Reads config-from-json.py output on stdin and prints 'export' lines configuring the ASP.NET Core host."""
import json, sys, shlex
c = json.load(sys.stdin)
env = {"DbProxy__AllowInsecureLoopback": "true", "DbProxy__IdleTimeoutSeconds": str(c["idleTimeoutSeconds"])}
for i, o in enumerate(c["allowedOrigins"]):
    env[f"DbProxy__AllowedOrigins__{i}"] = o
for t in c["targets"]:
    p = f"DbProxy__Targets__{t['name']}__"
    env[p + "Provider"] = t["provider"]
    env[p + "AllowChangeDatabase"] = str(c["allowChangeDatabase"]).lower()
    if t["provider"] == "sqlite":
        cs = "Data Source=" + t["file"]
    elif t["provider"] == "postgresql":
        cs = f"Host={t['host']};Port={t['port']};Database={t['database']}"
    elif t["provider"] == "sqlserver":
        cs = f"Server={t['host']},{t['port']};Database={t['database']};TrustServerCertificate=true"
    elif t["provider"] == "oracle":
        # the schema is the user given by the client; Self Tuning off keeps statement caching deterministic
        cs = f"Data Source={t['host']}:{t['port']}/{t['service']};Self Tuning=false"
    else:
        cs = f"Server={t['host']};Port={t['port']};Database={t['database']}"
    env[p + "ConnectionString"] = cs
    for i, o in enumerate(t["allowedOptions"]):
        env[p + f"AllowedOptions__{i}"] = o
for k, v in env.items():
    print(f"export {k}={shlex.quote(v)}")
