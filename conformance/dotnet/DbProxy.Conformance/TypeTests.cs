// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using Xunit;

namespace DbProxy.Conformance;

/// <summary>
/// Every data type of every database, read with GetValue, GetFieldType, GetDataTypeName and every typed
/// getter. These traces are the source of the per-database mapping tables in PROTOCOL.md section 11.
/// </summary>
public sealed class TypeTests : ConformanceTest
{
    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task TypeMatrix(string db) => Compare(db, async ctx =>
    {
        ctx.ExecQuiet(ctx.DropTable("conf_types"));
        foreach (var sql in TableSql(ctx)) ctx.Exec(sql);
        using (var cmd = ctx.Cmd(ctx.Sql(
                   sqlite: "SELECT * FROM conf_types ORDER BY rowid",
                   postgresql: "SELECT * FROM conf_types ORDER BY id",
                   sqlserver: "SELECT * FROM conf_types ORDER BY id",
                   mysql: "SELECT * FROM conf_types ORDER BY id",
                   oracle: "SELECT * FROM conf_types ORDER BY id")))
        using (var reader = await cmd.ExecuteReaderAsync())
        {
            ctx.T.Reader("table", reader, getters: true);
        }
        ctx.ExecQuiet(ctx.DropTable("conf_types"));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task LiteralMatrix(string db) => Compare(db, async ctx =>
    {
        using var cmd = ctx.Cmd(LiteralSql(ctx));
        using var reader = await cmd.ExecuteReaderAsync();
        ctx.T.Reader("literals", reader, getters: true);
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ScalarTypes(string db) => Compare(db, async ctx =>
    {
        foreach (var expr in ScalarExpressions(ctx))
        {
            using var cmd = ctx.Cmd("SELECT " + expr);
            await ctx.T.TryAsync("scalar " + expr, () => cmd.ExecuteScalarAsync());
        }
        using (var none = ctx.Cmd(ctx.Sql(
                   sqlite: "SELECT 1 WHERE 1=0",
                   postgresql: "SELECT 1 WHERE false",
                   sqlserver: "SELECT 1 WHERE 1=0",
                   mysql: "SELECT 1 FROM DUAL WHERE 1=0",
                   oracle: "SELECT 1 FROM DUAL WHERE 1=0")))
        {
            ctx.T.Try("scalar no rows", () => none.ExecuteScalar());
        }
    });

    private static IEnumerable<string> ScalarExpressions(Ctx ctx) => ctx.Db.Provider switch
    {
        "sqlite" => new[] { "1", "1.5", "'x'", "NULL", "x'00ff'", "9223372036854775807" },
        "postgresql" => new[] { "1", "1::smallint", "1.5", "1.5::float8", "'x'", "NULL", "'NaN'::numeric", "now() IS NOT NULL", "'2024-01-02'::date", "'{1,2}'::int[]", "1e40::numeric" },
        "sqlserver" => new[] { "1", "CAST(1 AS tinyint)", "1.5", "CAST(1.5 AS float)", "'x'", "NULL", "CAST(12345678901234567890123456789012345678 AS decimal(38,0))", "CAST('01:02:03' AS time)", "CAST('2024-01-02' AS date)" },
        "oracle" => new[] { "1", "1.5", "'x'", "''", "NULL", "CAST(1.5 AS BINARY_DOUBLE)", "CAST(1.5 AS BINARY_FLOAT)", "DATE '2024-01-02'",
            "TIMESTAMP '2024-01-02 03:04:05.1234567'", "1e40", "CAST(7 AS NUMBER(5))", "INTERVAL '1-2' YEAR TO MONTH",
            "INTERVAL '1 02:03:04.5' DAY TO SECOND", "TRUE", "HEXTORAW('00FF')", "TO_CLOB('clob')" },
        _ => new[] { "1", "1.5", "'x'", "NULL", "CAST(1.5 AS DOUBLE)", "CAST('2024-01-02' AS DATE)", "CAST(18446744073709551615 AS UNSIGNED)" },
    };

    private static string[] TableSql(Ctx ctx) => ctx.Db.Provider switch
    {
        "sqlite" => new[]
        {
            @"CREATE TABLE conf_types (c_integer INTEGER, c_int INT, c_bigint BIGINT, c_real REAL, c_double DOUBLE, c_float FLOAT,
                c_numeric NUMERIC, c_decimal DECIMAL(10,2), c_text TEXT, c_varchar VARCHAR(20), c_blob BLOB, c_boolean BOOLEAN,
                c_date DATE, c_datetime DATETIME, c_guid GUID, c_none)",
            @"INSERT INTO conf_types VALUES (42, -7, 9223372036854775807, 1.5, -2.25, 3.0, 10, 12.34, 'hello', 'wörld 😀', x'00FF10', 1,
                '2024-02-29', '2024-02-29 13:14:15.1234567', '6f9619ff-8b86-d011-b42d-00c04fc964ff', 'any')",
            @"INSERT INTO conf_types VALUES (-9223372036854775808, 0, 0, 1e308, -0.0, 0.1, '12.5', 'abc', '', '', x'', 0,
                '0001-01-01', '9999-12-31 23:59:59.9999999', x'00112233445566778899AABBCCDDEEFF', 1.5)",
            "INSERT INTO conf_types VALUES (NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)",
            @"INSERT INTO conf_types VALUES ('12abc', '2.5', 2.5, '1e3', 'x', 7, 42, 8, 123, 4.5, 'blob-as-text', 'yes',
                20240229, 2460000.5, 5, x'01')",
        },
        "postgresql" => new[]
        {
            "DROP TYPE IF EXISTS conf_mood",
            "CREATE TYPE conf_mood AS ENUM ('sad', 'happy')",
            @"CREATE TABLE conf_types (id int PRIMARY KEY, c_smallint smallint, c_int int, c_bigint bigint, c_real real, c_double double precision,
                c_numeric numeric, c_dec numeric(10,2), c_bignum numeric, c_money money, c_text text, c_varchar varchar(20), c_char char(5),
                c_qchar ""char"", c_name name, c_bytea bytea, c_bool boolean, c_date date, c_time time, c_timetz timetz, c_ts timestamp,
                c_tstz timestamptz, c_interval interval, c_uuid uuid, c_json json, c_jsonb jsonb, c_xml xml, c_intarr int[], c_textarr text[],
                c_oid oid, c_mood conf_mood)",
            @"INSERT INTO conf_types VALUES (1, 32767, 2147483647, 9223372036854775807, 1.5, 2.25, 12.340, 12.34,
                123456789012345678901234567890.123456789, 12.34, 'hello', 'wörld 😀', 'c', 'x', 'nm', '\x00ff10', true,
                '2024-02-29', '13:14:15.123456', '13:14:15+02', '2024-02-29 13:14:15.123456', '2024-02-29 13:14:15.123456+02',
                '1 day 02:03:04.5', 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', '{""a"":1}', '{""a"": 1}', '<x/>', '{1,2,3}', '{a,b}', 42, 'happy')",
            @"INSERT INTO conf_types VALUES (2, -32768, -2147483648, -9223372036854775808, 'NaN', '-Infinity', 'NaN', -0.01,
                1e-30, -0.5, '', '', '', 'y', '', '\x', false, 'infinity', '00:00:00', '23:59:59.999999-12', '-infinity', 'infinity',
                '1 mon 2 days', '00000000-0000-0000-0000-000000000000', 'null', '[]', '<a b=""1"">t</a>', '{1,NULL}', '{NULL,""x y""}', 0, 'sad')",
            @"INSERT INTO conf_types (id) VALUES (3)",
            @"INSERT INTO conf_types (id, c_date, c_ts, c_bignum, c_intarr) VALUES (4, '0001-01-01', '0001-01-01 00:00:00',
                99999999999999999999999999999, '{{1,2},{3,4}}')",
        },
        "sqlserver" => new[]
        {
            @"CREATE TABLE conf_types (id int PRIMARY KEY, c_tinyint tinyint, c_smallint smallint, c_int int, c_bigint bigint, c_bit bit,
                c_real real, c_float float, c_dec decimal(10,2), c_bigdec decimal(38,0), c_frac decimal(38,20), c_money money,
                c_smallmoney smallmoney, c_char char(5), c_varchar varchar(20), c_nchar nchar(5), c_nvarchar nvarchar(20),
                c_varcharmax varchar(max), c_text text, c_ntext ntext, c_binary binary(4), c_varbinary varbinary(10), c_image image,
                c_guid uniqueidentifier, c_date date, c_time time, c_datetime datetime, c_datetime2 datetime2, c_smalldatetime smalldatetime,
                c_dto datetimeoffset, c_xml xml, c_variant sql_variant)",
            @"INSERT INTO conf_types (id, c_tinyint, c_smallint, c_int, c_bigint, c_bit, c_real, c_float, c_dec, c_bigdec, c_frac, c_money,
                c_smallmoney, c_char, c_varchar, c_nchar, c_nvarchar, c_varcharmax, c_text, c_ntext, c_binary, c_varbinary, c_image, c_guid,
                c_date, c_time, c_datetime, c_datetime2, c_smalldatetime, c_dto, c_xml, c_variant) VALUES
                (1, 255, 32767, 2147483647, 9223372036854775807, 1, 1.5, 2.25, 12.34, 12345678901234567890123456789012345678,
                 123456789012345678.12345678901234567890, 922337203685477.5807, 214748.3647, 'c', 'abc', N'n', N'wörld 😀', REPLICATE('x', 10),
                 'text', N'ntext', 0x01, 0x00FF10, 0x0102, '6F9619FF-8B86-D011-B42D-00C04FC964FF', '2024-02-29', '13:14:15.1234567',
                 '2024-02-29 13:14:15.123', '2024-02-29 13:14:15.1234567', '2024-02-29 13:14', '2024-02-29 13:14:15.1234567 +02:00',
                 '<x/>', CAST(42 AS int))",
            @"INSERT INTO conf_types (id, c_tinyint, c_smallint, c_int, c_bigint, c_bit, c_real, c_float, c_dec, c_bigdec, c_frac, c_money,
                c_smallmoney, c_char, c_varchar, c_nchar, c_nvarchar, c_varcharmax, c_text, c_ntext, c_binary, c_varbinary, c_image, c_guid,
                c_date, c_time, c_datetime, c_datetime2, c_smalldatetime, c_dto, c_xml, c_variant) VALUES
                (2, 0, -32768, -2147483648, -9223372036854775808, 0, -0.0, 1e308, -0.01, -1, 0.00000000000000000001, -922337203685477.5808,
                 -214748.3648, '', '', N'', N'', '', '', N'', 0x, 0x, 0x, '00000000-0000-0000-0000-000000000000', '0001-01-01', '00:00:00',
                 '1753-01-01', '0001-01-01', '1900-01-01', '2000-01-01 00:00:00 -14:00', '<a b=""1"">t</a>', N'variant')",
            "INSERT INTO conf_types (id) VALUES (3)",
        },
        "oracle" => new[]
        {
            @"CREATE TABLE conf_types (id NUMBER(10) PRIMARY KEY, c_number NUMBER, c_num4 NUMBER(4), c_num9 NUMBER(9), c_num18 NUMBER(18),
                c_num38 NUMBER(38), c_dec NUMBER(10,2), c_negscale NUMBER(5,-2), c_float FLOAT, c_float10 FLOAT(10), c_bfloat BINARY_FLOAT,
                c_bdouble BINARY_DOUBLE, c_char CHAR(5), c_nchar NCHAR(5), c_varchar VARCHAR2(20), c_nvarchar NVARCHAR2(20), c_clob CLOB,
                c_nclob NCLOB, c_raw RAW(16), c_blob BLOB, c_date DATE, c_ts TIMESTAMP, c_ts3 TIMESTAMP(3), c_ts9 TIMESTAMP(9),
                c_tstz TIMESTAMP WITH TIME ZONE, c_tsltz TIMESTAMP WITH LOCAL TIME ZONE, c_iym INTERVAL YEAR TO MONTH,
                c_ids INTERVAL DAY TO SECOND, c_bool BOOLEAN, c_json JSON)",
            @"INSERT INTO conf_types VALUES (1, 12.5, 9999, 999999999, 999999999999999999, 1234567890123456789012345678, 12.34, 12345,
                1.5, 2.25, 1.5, 2.25, 'c', N'n', 'wörld 😀', N'wörld 😀', 'clob text', N'nclob 😀', HEXTORAW('00FF10'), HEXTORAW('0102'),
                DATE '2024-02-29', TIMESTAMP '2024-02-29 13:14:15.123456', TIMESTAMP '2024-02-29 13:14:15.123',
                TIMESTAMP '2024-02-29 13:14:15.1234567', TIMESTAMP '2024-02-29 13:14:15.123456 +02:00',
                TIMESTAMP '2024-02-29 13:14:15.123456', INTERVAL '1-2' YEAR TO MONTH, INTERVAL '1 02:03:04.5' DAY TO SECOND, TRUE, '{""a"":1}')",
            @"INSERT INTO conf_types VALUES (2, 1E125, -9999, -999999999, -999999999999999999, 99999999999999999999999999999999999999,
                -0.01, -99900, 1E-130, 0.1, BINARY_FLOAT_NAN, -BINARY_DOUBLE_INFINITY, ' ', N' ', ' ', N' ', EMPTY_CLOB(), EMPTY_CLOB(),
                HEXTORAW('00'), EMPTY_BLOB(), DATE '0001-01-01', TIMESTAMP '9999-12-31 23:59:59.999999', TIMESTAMP '0001-01-01 00:00:00',
                TIMESTAMP '9999-12-31 23:59:59.9999999', TIMESTAMP '2000-01-01 00:00:00 -12:00', TIMESTAMP '1970-01-01 00:00:00',
                INTERVAL '-5-0' YEAR TO MONTH, INTERVAL '-99 23:59:59.999999' DAY TO SECOND, FALSE, '[]')",
            "INSERT INTO conf_types (id) VALUES (3)",
            @"INSERT INTO conf_types (id, c_number, c_dec, c_float, c_tstz) VALUES (4, -123.456, 0, 123456789012345678901234567890.5,
                TIMESTAMP '2024-07-01 12:00:00 +14:00')",
        },
        _ => new[]
        {
            @"CREATE TABLE conf_types (id INT PRIMARY KEY, c_tinyint TINYINT, c_bool TINYINT(1), c_utinyint TINYINT UNSIGNED,
                c_smallint SMALLINT, c_usmallint SMALLINT UNSIGNED, c_mediumint MEDIUMINT, c_int INT, c_uint INT UNSIGNED, c_bigint BIGINT,
                c_ubigint BIGINT UNSIGNED, c_float FLOAT, c_double DOUBLE, c_dec DECIMAL(10,2), c_bigdec DECIMAL(65,30), c_bit BIT(8),
                c_char CHAR(5), c_varchar VARCHAR(20), c_text TEXT, c_binary BINARY(4), c_varbinary VARBINARY(10), c_blob BLOB,
                c_date DATE, c_datetime DATETIME(6), c_timestamp TIMESTAMP(6) NULL, c_time TIME(6), c_year YEAR, c_enum ENUM('a','b'),
                c_set SET('x','y'), c_json JSON, c_guid CHAR(36), c_guidbin BINARY(16)) CHARACTER SET utf8mb4",
            @"INSERT INTO conf_types VALUES (1, 127, 1, 255, 32767, 65535, 8388607, 2147483647, 4294967295, 9223372036854775807,
                18446744073709551615, 1.5, 2.25, 12.34, 12345678901234567890123456789012345.123456789012345678901234567890, b'10101010',
                'c', 'wörld 😀', 'text', x'01', x'00FF10', x'0102', '2024-02-29', '2024-02-29 13:14:15.123456', '2024-02-29 13:14:15.123456',
                '13:14:15.123456', 2024, 'b', 'x,y', '{""a"": 1}', '6f9619ff-8b86-d011-b42d-00c04fc964ff', x'00112233445566778899AABBCCDDEEFF')",
            @"INSERT INTO conf_types VALUES (2, -128, 0, 0, -32768, 0, -8388608, -2147483648, 0, -9223372036854775808, 0, -0.0, 1e308,
                -0.01, -1, b'0', '', '', '', x'', x'', x'', '1000-01-01', '1000-01-01 00:00:00', '1970-01-02 00:00:00', '-838:59:59', 1901,
                'a', '', '[]', '00000000-0000-0000-0000-000000000000', x'00000000000000000000000000000000')",
            "INSERT INTO conf_types (id) VALUES (3)",
        },
    };

    private static string LiteralSql(Ctx ctx) => ctx.Db.Provider switch
    {
        "sqlite" => "SELECT 1 AS i, 1.5 AS r, 'x' AS t, x'0A' AS b, NULL AS n, 1=1 AS bo, typeof(1) AS ty, -9223372036854775808 AS minl, 1e-300 AS tiny, 'é' || char(128512) AS uni",
        "postgresql" => @"SELECT 1 AS i, 1.5 AS n, 'x' AS t, NULL AS u, true AS b, 1::int2 AS s, 1::int8 AS l, 1.5::float4 AS f4, 1.5::float8 AS f8,
                1e40::numeric AS bignum, 0.1234567890123456789012345678901234567890::numeric AS longscale, '{1,2}'::int8[] AS arr,
                '{1.5,2.5}'::float8[] AS farr, '{true,false}'::bool[] AS barr, ARRAY['2024-01-01'::date] AS darr,
                '00:00:01'::interval AS iv, '1 year'::interval AS ivm",
        "sqlserver" => @"SELECT 1 AS i, 1.5 AS n, 'x' AS t, N'x' AS nt, NULL AS u, CAST(1 AS bit) AS b, CAST(NULL AS int) AS ni,
                CAST(1.5 AS real) AS r, CAST('13:14:15' AS time) AS tm, CAST(0.1 AS decimal(38,37)) AS d37",
        "oracle" => @"SELECT 1 AS i, 1.5 AS n, 'x' AS t, N'x' AS nt, NULL AS u, '' AS e, TRUE AS b, 1 = 1 AS cmp, CAST(1.5 AS BINARY_FLOAT) AS bf,
                1.5d AS bd, CAST(1 AS NUMBER(5)) AS n5, CAST(1 AS NUMBER(12)) AS n12, CAST(1 AS INTEGER) AS ig, 1e40 AS big, -1e-130 AS tiny,
                DATE '2024-02-29' AS d, TIMESTAMP '2024-02-29 01:02:03.5' AS ts, INTERVAL '1' DAY AS iv, INTERVAL '3' MONTH AS ivm,
                HEXTORAW('0A') AS r, 'é' || UNISTR('\D83D\DE00') AS uni, CAST('ab' AS CHAR(4)) AS ch, ROWIDTOCHAR(NULL) AS rid",
        _ => "SELECT 1 AS i, 1.5 AS n, 'x' AS t, NULL AS u, TRUE AS b, 1.5E0 AS d, CAST(1 AS UNSIGNED) AS un, CAST(-1 AS SIGNED) AS sg, X'0A' AS bin, CAST('2024-02-29 01:02:03.5' AS DATETIME(1)) AS dt, CAST('01:02:03' AS TIME) AS tm",
    };
}
