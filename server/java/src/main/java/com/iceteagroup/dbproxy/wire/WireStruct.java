// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import java.util.ArrayList;
import java.util.List;

/** A decoded Struct: field id to decoded value, in wire order. */
public final class WireStruct {
    private final List<Integer> ids = new ArrayList<>(8);
    private final List<Object> values = new ArrayList<>(8);

    public void add(int id, Object value) {
        ids.add(id);
        values.add(value);
    }

    public int size() {
        return ids.size();
    }

    public boolean has(int id) {
        return ids.contains(id);
    }

    /** The value of a field, or null when absent (a present Null field yields DbNull). */
    public Object get(int id) {
        int i = ids.indexOf(id);
        return i < 0 ? null : values.get(i);
    }

    public int getInt32(int id, int defaultValue) {
        return get(id) instanceof Integer i ? i : defaultValue;
    }

    public int getInt32(int id) {
        return getInt32(id, 0);
    }

    public boolean getBool(int id, boolean defaultValue) {
        return get(id) instanceof Boolean b ? b : defaultValue;
    }

    public boolean getBool(int id) {
        return getBool(id, false);
    }

    public String getString(int id) {
        return get(id) instanceof String s ? s : null;
    }

    public byte[] getBinary(int id) {
        return get(id) instanceof byte[] b ? b : null;
    }

    public WireStruct getStruct(int id) {
        return get(id) instanceof WireStruct s ? s : null;
    }

    @SuppressWarnings("unchecked")
    public List<Object> getList(int id) {
        return get(id) instanceof List<?> l ? (List<Object>) l : null;
    }

    @Override
    public String toString() {
        var sb = new StringBuilder("{");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(ids.get(i)).append('=');
            Object v = values.get(i);
            sb.append(v instanceof byte[] b ? "byte[" + b.length + "]" : String.valueOf(v));
        }
        return sb.append('}').toString();
    }
}
