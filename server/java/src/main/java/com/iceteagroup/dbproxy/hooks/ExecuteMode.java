// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/** What an execute operation was asked to produce. */
public enum ExecuteMode {
    /** ExecuteNonQuery: the result is an {@link Integer} (records affected). */
    NON_QUERY,
    /** ExecuteScalar: the result is the value (null = no rows, {@code WireValues.DbNull.INSTANCE} = DBNull). */
    SCALAR,
    /** ExecuteReader: the result is a {@link com.iceteagroup.dbproxy.provider.ProxyReader}. */
    READER
}
