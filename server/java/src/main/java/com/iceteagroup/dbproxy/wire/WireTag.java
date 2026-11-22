// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

/** Tag bytes of the binary encoding (PROTOCOL.md 4.2). */
public final class WireTag {
    private WireTag() {
    }

    public static final int NULL = 0x00;
    public static final int FALSE = 0x01;
    public static final int TRUE = 0x02;
    public static final int BYTE = 0x03;
    public static final int SBYTE = 0x04;
    public static final int INT16 = 0x05;
    public static final int UINT16 = 0x06;
    public static final int INT32 = 0x07;
    public static final int UINT32 = 0x08;
    public static final int INT64 = 0x09;
    public static final int UINT64 = 0x0A;
    public static final int SINGLE = 0x0B;
    public static final int DOUBLE = 0x0C;
    public static final int DECIMAL = 0x0D;
    public static final int DECIMAL_SPECIAL = 0x0E;
    public static final int STRING = 0x0F;
    public static final int CHAR = 0x10;
    public static final int GUID = 0x11;
    public static final int BINARY = 0x12;
    public static final int DATETIME = 0x13;
    public static final int DATETIMEOFFSET = 0x14;
    public static final int TIMESPAN = 0x15;
    public static final int DATEONLY = 0x16;
    public static final int TIMEONLY = 0x17;
    public static final int ARRAY = 0x18;
    public static final int VALUE_ERROR = 0x19;
    public static final int TYPE_REF = 0x1A;

    public static final int LIST = 0x20;
    public static final int STRUCT = 0x21;
    public static final int ROW_BLOCK = 0x22;
    public static final int TABLE = 0x23;

    /** CLR full name of the .NET type a data tag surfaces as on the client, or null. */
    public static String clrName(int tag) {
        return switch (tag) {
            case FALSE, TRUE -> "System.Boolean";
            case BYTE -> "System.Byte";
            case SBYTE -> "System.SByte";
            case INT16 -> "System.Int16";
            case UINT16 -> "System.UInt16";
            case INT32 -> "System.Int32";
            case UINT32 -> "System.UInt32";
            case INT64 -> "System.Int64";
            case UINT64 -> "System.UInt64";
            case SINGLE -> "System.Single";
            case DOUBLE -> "System.Double";
            case DECIMAL, DECIMAL_SPECIAL -> "System.Decimal";
            case STRING -> "System.String";
            case CHAR -> "System.Char";
            case GUID -> "System.Guid";
            case BINARY -> "System.Byte[]";
            case DATETIME -> "System.DateTime";
            case DATETIMEOFFSET -> "System.DateTimeOffset";
            case TIMESPAN -> "System.TimeSpan";
            case DATEONLY -> "System.DateOnly";
            case TIMEONLY -> "System.TimeOnly";
            case TYPE_REF -> "System.Type";
            default -> null;
        };
    }
}
