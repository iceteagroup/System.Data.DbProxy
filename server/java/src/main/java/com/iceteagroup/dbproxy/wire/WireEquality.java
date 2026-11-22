// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Value equality that treats byte[] by content (used by tests and ArrayValue.equals). */
public final class WireEquality {
    private WireEquality() {
    }

    public static boolean valueEquals(Object a, Object b) {
        if (a instanceof byte[] x && b instanceof byte[] y) return Arrays.equals(x, y);
        if (a instanceof List<?> x && b instanceof List<?> y) return listEquals(x, y);
        return Objects.equals(a, b);
    }

    public static boolean listEquals(List<?> a, List<?> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!valueEquals(a.get(i), b.get(i))) return false;
        }
        return true;
    }
}
