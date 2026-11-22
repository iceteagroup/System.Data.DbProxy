#!/usr/bin/env python3
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

"""Prints the conformance targets (from conformance.json and the DBPROXY_* environment) as JSON lines that the
server scripts turn into their own configuration:
{"name":..., "provider":..., "host":..., "port":..., "database":..., "file":..., "allowedOptions":[...]}"""
import json, os, sys
here = os.path.dirname(os.path.abspath(__file__))
cfg = json.load(open(os.environ.get('DBPROXY_CONFORMANCE_CONFIG', os.path.join(here, '..', 'conformance.json'))))
dbname = os.environ.get('DBPROXY_DATABASE_NAME')
out = {'idleTimeoutSeconds': cfg['idleTimeoutSeconds'], 'allowedOrigins': cfg.get('allowedOrigins', []),
       'allowChangeDatabase': cfg.get('allowChangeDatabase', False), 'targets': []}
for name, t in cfg['targets'].items():
    t = dict(t)
    t['name'] = name
    t['allowedOptions'] = cfg.get('allowedOptions', {}).get(name, [])
    if t['provider'] == 'sqlite':
        t['file'] = os.environ.get('DBPROXY_SQLITE_FILE') or (f'/tmp/dbproxy-conformance/{dbname}.db' if dbname else t['file'])
        os.makedirs(os.path.dirname(t['file']), exist_ok=True)
    elif dbname:
        t['database'] = dbname
    out['targets'].append(t)
json.dump(out, sys.stdout, indent=2)
