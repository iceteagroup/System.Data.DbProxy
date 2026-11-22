// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireStruct;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** MySqlConnector behaviour reproduced without a server: SQL parameter substitution, number parsing and formatting. */
class MySqlEmulationTest {
    private static ParamSpec param(String name, Object value) {
        var s = new WireStruct();
        s.add(F.PARAM_NAME, name);
        s.add(F.PARAM_VALUE, value);
        return new ParamSpec(0, s);
    }

    private static String bind(String sql, List<ParamSpec> params, boolean allowUserVariables) throws ProxyException {
        var out = new SqlOut();
        MySqlText.bind(sql, params, new MySqlText.Options(allowUserVariables, false, false, false), out);
        return new String(out.toBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void substitutesNamedParametersOutsideLiteralsAndComments() throws Exception {
        var p = List.of(param("@p", 5), param("q", "it's"));
        assertEquals("SELECT 5, 'it''s', '@p' -- @q\n", bind("SELECT @p, ?q, '@p' -- @q\n", p, false));
        assertEquals("SELECT 5 # @x\n", bind("SELECT @P # @x", p, false));
        assertEquals("SELECT `@p`, \"@p\"", bind("SELECT `@p`, \"@p\"", p, false));
    }

    @Test
    void positionalParametersFollowTheCollectionOrder() throws Exception {
        assertEquals("SELECT 1, 'a\\\\b'", bind("SELECT ?, ?", List.of(param("x", 1), param("y", "a\\b")), false));
        var ex = assertThrows(ProxyException.class, () -> bind("SELECT ?, ?", List.of(param("x", 1)), false));
        assertEquals("Parameter index 1 is invalid when only 1 parameter is defined.", ex.error().message);
    }

    @Test
    void undefinedParameterNeedsAllowUserVariables() throws Exception {
        var ex = assertThrows(ProxyException.class, () -> bind("SELECT @p", List.of(), false));
        assertEquals("Parameter '@p' must be defined. To use this as a variable, set 'Allow User Variables=true' in the connection string.",
                ex.error().message);
        assertEquals(0, ex.error().number);
        assertNull(ex.error().sqlState);
        assertEquals("SET @x = 1", bind("SET @x = 1", List.of(), true));
        assertEquals("GRANT ALL ON db.* TO u@localhost", bind("GRANT ALL ON db.* TO u@localhost", List.of(), false));
    }

    @Test
    void binaryValuesTravelAsRawBytes() throws Exception {
        var out = new SqlOut();
        MySqlText.bind("SELECT @b", List.of(param("b", new byte[] {0, 1, (byte) 0xFF, '\''})), new MySqlText.Options(false, false, false, false), out);
        byte[] expected = {'S', 'E', 'L', 'E', 'C', 'T', ' ', '_', 'b', 'i', 'n', 'a', 'r', 'y', '\'', '\\', '0', 1, (byte) 0xFF, '\'', '\'', '\''};
        assertEquals(new String(expected, StandardCharsets.ISO_8859_1), new String(out.toBytes(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void doublesUseRoundTripFormatting() {
        assertEquals("0.3333333333333333", NetFormat.roundTrip(1.0 / 3));
        assertEquals("1E+15", NetFormat.roundTrip(1e15));
        assertEquals("123456789012345", NetFormat.roundTrip(123456789012345.0));
        assertEquals("0.0001", NetFormat.roundTrip(0.0001));
        assertEquals("1E-05", NetFormat.roundTrip(0.00001));
        assertEquals("-60", NetFormat.roundTrip(-60.0));
        assertEquals("2.5", NetFormat.roundTrip(2.5f));
        assertEquals("1E+07", NetFormat.roundTrip(1e7f));
        assertEquals("-0", NetFormat.roundTrip(-0.0));
    }

    @Test
    void timeAndDateLiterals() {
        assertEquals("-838:59:59.000000", NetFormat.timeSpan(-30_203_990_000_000L));
        assertEquals("2024-02-29 13:14:15.123456", NetFormat.dateTime(638448092551234567L));
    }

    private static String dec(String s) {
        var d = NetDecimal.parse(s.getBytes(StandardCharsets.US_ASCII), 0, s.length());
        return d == null ? null : d.toPlainString();
    }

    @Test
    void decimalsParseLikeSystemDecimal() {
        assertEquals("12.340", dec("12.340"));
        assertEquals("0.00", dec("0.00"));
        assertEquals("-1.0000000000000000000000000000", dec("-1.000000000000000000000000000000"));
        assertEquals("79228162514264337593543950335", dec("79228162514264337593543950335"));
        assertNull(dec("79228162514264337593543950336"));
        assertNull(dec("99999999999999999999999999999999999.000000000000000000000000000000"));
        assertEquals("0.3333333333333333333333333333", dec("0.33333333333333333333333333333333"));
        assertEquals("2.5", dec("25E-1"));
        assertNull(dec("1.2.3"));
        assertNull(dec(""));
    }

    @Test
    void columnTypesMapLikeTypeMapper() {
        assertEquals(MyTypes.BOOL, MyTypes.dbTypeOf(MyTypes.T_TINY, 0, 1, 63, true));
        assertEquals(MyTypes.UBYTE, MyTypes.dbTypeOf(MyTypes.T_TINY, MyTypes.F_UNSIGNED, 3, 63, true));
        assertEquals(MyTypes.GUID, MyTypes.dbTypeOf(MyTypes.T_STRING, 0, 144, 45, true));
        assertEquals(MyTypes.STRING, MyTypes.dbTypeOf(MyTypes.T_STRING, 0, 20, 45, true));
        assertEquals(MyTypes.BINARY, MyTypes.dbTypeOf(MyTypes.T_STRING, 0, 16, 63, true));
        assertEquals(MyTypes.TEXT, MyTypes.dbTypeOf(MyTypes.T_BLOB, 0, 65535, 45, true));
        var c = new MyColumn("c", "c", "t", "t", "db", MyTypes.T_STRING, 0, 20, 0, 45, true);
        assertEquals("CHAR(5)", c.dataTypeName());
        assertEquals("System.String", c.clrType());
        assertTrue(MyTypes.meta(MyTypes.INT24).simple().equals("MEDIUMINT"));
    }

    @Test
    void procedureParameterTypes() {
        assertEquals(MyTypes.INT32, MyConnectionHandle.parseDataType("int(11)")[0]);
        assertEquals(MyTypes.BOOL, MyConnectionHandle.parseDataType("tinyint(1)")[0]);
        assertEquals(MyTypes.VARCHAR, MyConnectionHandle.parseDataType("varchar(20) CHARSET utf8mb4 COLLATE utf8mb4_general_ci")[0]);
        assertEquals(MyTypes.GUID, MyConnectionHandle.parseDataType("char(36)")[0]);
        assertEquals(MyTypes.UINT64, MyConnectionHandle.parseDataType("bigint(20) unsigned")[0]);
    }
}
