// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Shared between the DbProxy client and the ASP.NET Core server (linked source).

using System.Collections.Generic;
using System.Data.SqlTypes;
using System.Diagnostics.CodeAnalysis;
using System.Numerics;

namespace System.Data.DbProxy.Protocol
{
    /// <summary>
    /// Maps CLR full type names to Type objects without reflection (trimming/AOT safe), for the
    /// types that can appear as field types, schema-table DataType values or DataTable column types.
    /// </summary>
    internal static class ClrTypeMap
    {
        private static readonly Dictionary<string, Type> s_byName = Build();

        private static Dictionary<string, Type> Build()
        {
            var types = new[]
            {
                typeof(object), typeof(DBNull), typeof(Type), typeof(Array),
                typeof(bool), typeof(byte), typeof(sbyte), typeof(short), typeof(ushort), typeof(int), typeof(uint),
                typeof(long), typeof(ulong), typeof(float), typeof(double), typeof(decimal), typeof(string), typeof(char),
                typeof(Guid), typeof(byte[]), typeof(char[]), typeof(DateTime), typeof(DateTimeOffset), typeof(TimeSpan),
                typeof(DateOnly), typeof(TimeOnly), typeof(BigInteger), typeof(object[]),
                typeof(bool[]), typeof(short[]), typeof(int[]), typeof(long[]), typeof(float[]), typeof(double[]),
                typeof(decimal[]), typeof(string[]), typeof(Guid[]), typeof(DateTime[]), typeof(DateTimeOffset[]),
                typeof(TimeSpan[]), typeof(byte[][]), typeof(char[]), typeof(DateOnly[]), typeof(TimeOnly[]),
                typeof(sbyte[]), typeof(ushort[]), typeof(uint[]), typeof(ulong[]),
                typeof(SqlBinary), typeof(SqlBoolean), typeof(SqlByte), typeof(SqlDateTime), typeof(SqlDecimal),
                typeof(SqlDouble), typeof(SqlGuid), typeof(SqlInt16), typeof(SqlInt32), typeof(SqlInt64),
                typeof(SqlMoney), typeof(SqlSingle), typeof(SqlString), typeof(SqlXml), typeof(SqlChars), typeof(SqlBytes),
            };
            var map = new Dictionary<string, Type>(StringComparer.Ordinal);
            foreach (var t in types) map[t.FullName!] = t;
            return map;
        }

        /// <summary>Returns the Type for a full name, or null when the name is not a known BCL type.</summary>
        [UnconditionalSuppressMessage("Trimming", "IL2073", Justification = "Only statically referenced BCL types are in the map; DataColumn needs their members only for complex types, none of which are mapped.")]
        [UnconditionalSuppressMessage("Trimming", "IL2068", Justification = "As above.")]
        [return: DynamicallyAccessedMembers(DynamicallyAccessedMemberTypes.PublicFields | DynamicallyAccessedMemberTypes.PublicProperties)]
        public static Type? Find(string? fullName)
        {
            if (fullName is null) return null;
            return s_byName.TryGetValue(fullName, out var t) ? t : null;
        }

        /// <summary>The Type for a full name; unknown names map to typeof(object).</summary>
        [return: DynamicallyAccessedMembers(DynamicallyAccessedMemberTypes.PublicFields | DynamicallyAccessedMemberTypes.PublicProperties)]
        public static Type FindOrObject(string? fullName) => Find(fullName) ?? typeof(object);

        /// <summary>The CLR type surfaced on the client for a wire tag.</summary>
        public static Type? ForTag(WireTag tag) => tag switch
        {
            WireTag.False or WireTag.True => typeof(bool),
            WireTag.Byte => typeof(byte),
            WireTag.SByte => typeof(sbyte),
            WireTag.Int16 => typeof(short),
            WireTag.UInt16 => typeof(ushort),
            WireTag.Int32 => typeof(int),
            WireTag.UInt32 => typeof(uint),
            WireTag.Int64 => typeof(long),
            WireTag.UInt64 => typeof(ulong),
            WireTag.Single => typeof(float),
            WireTag.Double => typeof(double),
            WireTag.Decimal or WireTag.DecimalSpecial => typeof(decimal),
            WireTag.String => typeof(string),
            WireTag.Char => typeof(char),
            WireTag.Guid => typeof(Guid),
            WireTag.Binary => typeof(byte[]),
            WireTag.DateTime => typeof(DateTime),
            WireTag.DateTimeOffset => typeof(DateTimeOffset),
            WireTag.TimeSpan => typeof(TimeSpan),
            WireTag.DateOnly => typeof(DateOnly),
            WireTag.TimeOnly => typeof(TimeOnly),
            WireTag.TypeRef => typeof(Type),
            _ => null,
        };
    }
}
