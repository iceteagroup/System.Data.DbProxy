# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

import sys, os, re, collections
root = sys.argv[1]
only = sys.argv[2] if len(sys.argv) > 2 else None
for db in sorted(os.listdir(root)):
    d = os.path.join(root, db)
    for f in sorted(os.listdir(d)):
        if not f.endswith('.native.txt'): continue
        test = f[:-len('.native.txt')]
        if only and only not in test: continue
        n = open(os.path.join(d, f)).read().split('\n')
        p = open(os.path.join(d, test + '.proxy.txt')).read().split('\n')
        # value type per cell from native GetValue lines
        vtype = {}
        for line in n:
            m = re.match(r'^(\S+ r\d+\.\d+\.\d+) = ([^:]+):', line)
            if m: vtype[m.group(1)] = m.group(2)
        groups = collections.Counter(); examples = {}
        other = []
        for i in range(max(len(n), len(p))):
            a = n[i] if i < len(n) else '<missing>'; b = p[i] if i < len(p) else '<missing>'
            if a == b: continue
            m = re.match(r'^(\S+ r\d+\.\d+\.\d+) (\S+) (=|->) (.*)$', a)
            mb = re.match(r'^(\S+ r\d+\.\d+\.\d+) (\S+) (=|->) (.*)$', b)
            if m and mb and m.group(1) == mb.group(1):
                cell = m.group(1); getter = m.group(2)
                no = 'ok:' + m.group(4).split(':')[0] if m.group(3) == '=' else 'EX:' + m.group(4).split(' ')[0]
                po = 'ok:' + mb.group(4).split(':')[0] if mb.group(3) == '=' else 'EX:' + mb.group(4).split(' ')[0]
                key = (vtype.get(cell, '?'), getter, no, po)
                groups[key] += 1; examples.setdefault(key, (a, b))
            else:
                other.append((i, a, b))
        if not groups and not other: continue
        print(f'==== {db} {test}: {sum(groups.values())} getter diffs, {len(other)} other')
        for k, c in sorted(groups.items()):
            print(f'  {c:3d} src={k[0]:28s} {k[1]:20s} native={k[2]:32s} proxy={k[3]}')
        for i, a, b in other[:int(os.environ.get('OTHER', '12'))]:
            print(f'  [{i}] N: {a[:220]}'); print(f'  [{i}] P: {b[:220]}')
