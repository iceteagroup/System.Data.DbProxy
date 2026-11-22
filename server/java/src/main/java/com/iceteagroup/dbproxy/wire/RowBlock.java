// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import java.util.List;

/** A decoded RowBlock (used by tests and tools; the server writes blocks directly). */
public record RowBlock(int columns, int rows, List<Object> cells) {
    public Object cell(int row, int column) {
        return cells.get(row * columns + column);
    }
}
