// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics.CodeAnalysis;
using System.Globalization;

namespace System.Data.DbProxy
{
    /// <summary>A command parameter. Its value travels to the server with its exact .NET type.</summary>
    public sealed class DbProxyParameter : DbParameter, ICloneable
    {
        private string _name = string.Empty;
        private string _sourceColumn = string.Empty;
        private object? _value;
        private DbType? _dbType;
        private ParameterDirection _direction = ParameterDirection.Input;

        public DbProxyParameter() { }

        public DbProxyParameter(string? parameterName, object? value)
        {
            ParameterName = parameterName;
            Value = value;
        }

        public DbProxyParameter(string? parameterName, DbType dbType)
        {
            ParameterName = parameterName;
            DbType = dbType;
        }

        public DbProxyParameter(string? parameterName, DbType dbType, int size)
            : this(parameterName, dbType)
        {
            Size = size;
        }

        public DbProxyParameter(string? parameterName, DbType dbType, int size, string? sourceColumn)
            : this(parameterName, dbType, size)
        {
            SourceColumn = sourceColumn;
        }

        /// <summary>True when the application set <see cref="DbType"/> explicitly (only then is it sent).</summary>
        public bool IsDbTypeSet => _dbType.HasValue;

        internal DbProxyParameterCollection? Parent { get; set; }

        /// <summary>Provider of the open connection whose command created this parameter, if any.</summary>
        internal string? CreatorProvider { get; set; }

        private string? Provider => Parent?.Owner?.Connection?.Session?.Info.Provider ?? CreatorProvider;

        /// <inheritdoc />
        /// <remarks>When not set explicitly, inferred from the value as the target's reference driver infers it.</remarks>
        public override DbType DbType
        {
            get => _dbType ?? InferDbType(_value, Provider);
            set
            {
                // ODP.NET refuses the DbTypes it has no OracleDbType for as soon as they are set.
                if (Provider == ValueConverter.Oracle && value is DbType.Currency or DbType.Guid or DbType.SByte or DbType.UInt16 or DbType.UInt32
                        or DbType.UInt64 or DbType.VarNumeric or DbType.Xml or DbType.DateTime2)
                    throw new ArgumentException("Value does not fall within the expected range.");
                _dbType = value;
            }
        }

        /// <summary>
        /// Optional database type name (for example "jsonb", "nvarchar(max)", "geometry") passed to the
        /// server-side parameter where the driver supports it (Npgsql DataTypeName; SqlClient SqlDbType by name).
        /// </summary>
        public string? DataTypeName { get; set; }

        /// <inheritdoc />
        public override ParameterDirection Direction
        {
            get => _direction;
            set
            {
                if (value is not (ParameterDirection.Input or ParameterDirection.Output or ParameterDirection.InputOutput or ParameterDirection.ReturnValue))
                    throw new ArgumentOutOfRangeException(nameof(value), value, "Invalid ParameterDirection value.");
                _direction = value;
            }
        }

        /// <inheritdoc />
        public override bool IsNullable { get; set; }

        /// <inheritdoc />
        [AllowNull]
        public override string ParameterName
        {
            get => _name;
            set => _name = value ?? string.Empty;
        }

        /// <inheritdoc />
        public override int Size { get; set; }

        /// <inheritdoc />
        public override byte Precision { get; set; }

        /// <inheritdoc />
        public override byte Scale { get; set; }

        /// <inheritdoc />
        [AllowNull]
        public override string SourceColumn
        {
            get => _sourceColumn;
            set => _sourceColumn = value ?? string.Empty;
        }

        /// <inheritdoc />
        public override bool SourceColumnNullMapping { get; set; }

        /// <inheritdoc />
        public override DataRowVersion SourceVersion { get; set; } = DataRowVersion.Current;

        /// <inheritdoc />
        public override object? Value
        {
            get => _value;
            set
            {
                // ODP.NET refuses values of the CLR types it cannot bind as soon as they are set.
                if (Provider == ValueConverter.Oracle && value is sbyte or Guid or DateOnly or TimeOnly or uint or ulong or ushort)
                    throw new ArgumentException("Value does not fall within the expected range.");
                _value = value;
            }
        }

        /// <inheritdoc />
        public override void ResetDbType() => _dbType = null;

        internal static DbType InferDbType(object? value, string? provider)
        {
            switch (provider)
            {
                case ValueConverter.Sqlite:
                    return DbType.String; // Microsoft.Data.Sqlite does not infer DbType
                case ValueConverter.PostgreSql:
                    return value switch
                    {
                        byte or sbyte => DbType.Int16,
                        char => DbType.String,
                        DateTime dt => dt.Kind == DateTimeKind.Utc ? DbType.DateTime : DbType.DateTime2,
                        DateTimeOffset => DbType.DateTime,
                        TimeSpan or null or DBNull or uint or ulong or ushort or Array and not byte[] => DbType.Object,
                        _ => InferDbType(value),
                    };
                case ValueConverter.SqlServer:
                    return value switch
                    {
                        sbyte or uint or ulong or ushort or Array and not byte[] and not char[] =>
                            throw new ArgumentException($"No mapping exists from object type {value.GetType().FullName} to a known managed provider native type."),
                        char => DbType.String,
                        _ => InferDbType(value),
                    };
                case ValueConverter.MySql:
                    return value switch
                    {
                        char => DbType.String,
                        Array and not byte[] => DbType.String,
                        _ => InferDbType(value),
                    };
                case ValueConverter.Oracle:
                    return value switch
                    {
                        char or null or DBNull => DbType.String,
                        DateTimeOffset => DbType.DateTime,
                        TimeSpan => DbType.Object,
                        // Array binding: the element type decides.
                        Array a and not byte[] and not char[] => InferDbType(DefaultOf(a.GetType().GetElementType()!), ValueConverter.Oracle),
                        _ => InferDbType(value),
                    };
                default:
                    return InferDbType(value);
            }
        }

        private static object? DefaultOf(Type t) => t == typeof(string) ? string.Empty : t.IsValueType ? Activator.CreateInstance(t) : null;

        internal static DbType InferDbType(object? value) => value switch
        {
            null or DBNull => DbType.String,
            string => DbType.String,
            char => DbType.StringFixedLength,
            char[] => DbType.String,
            bool => DbType.Boolean,
            byte => DbType.Byte,
            sbyte => DbType.SByte,
            short => DbType.Int16,
            ushort => DbType.UInt16,
            int => DbType.Int32,
            uint => DbType.UInt32,
            long => DbType.Int64,
            ulong => DbType.UInt64,
            float => DbType.Single,
            double => DbType.Double,
            decimal => DbType.Decimal,
            DateTime => DbType.DateTime,
            DateTimeOffset => DbType.DateTimeOffset,
            DateOnly => DbType.Date,
            TimeOnly => DbType.Time,
            TimeSpan => DbType.Time,
            Guid => DbType.Guid,
            byte[] => DbType.Binary,
            _ => DbType.Object,
        };

        /// <summary>Creates a copy of the parameter.</summary>
        public DbProxyParameter Clone()
        {
            var p = new DbProxyParameter
            {
                _name = _name,
                _value = _value is ICloneable c ? c.Clone() : _value,
                _dbType = _dbType,
                _direction = _direction,
                IsNullable = IsNullable,
                Size = Size,
                Precision = Precision,
                Scale = Scale,
                _sourceColumn = _sourceColumn,
                SourceColumnNullMapping = SourceColumnNullMapping,
                SourceVersion = SourceVersion,
                DataTypeName = DataTypeName,
            };
            return p;
        }

        object ICloneable.Clone() => Clone();

        public override string ToString() => _name;
    }

    /// <summary>The parameters of a <see cref="DbProxyCommand"/>.</summary>
    public sealed class DbProxyParameterCollection : DbParameterCollection, IList<DbProxyParameter>
    {
        private readonly List<DbProxyParameter> _items = new();

        internal DbProxyParameterCollection() { }

        internal DbProxyCommand? Owner { get; set; }

        private DbProxyParameter Adopt(DbProxyParameter p)
        {
            p.Parent = this;
            return p;
        }

        public override int Count => _items.Count;
        public override object SyncRoot => ((ICollection)_items).SyncRoot;
        public override bool IsFixedSize => false;
        public override bool IsReadOnly => false;
        public override bool IsSynchronized => false;

        bool ICollection<DbProxyParameter>.IsReadOnly => false;

        public new DbProxyParameter this[int index]
        {
            get => _items[index];
            set => _items[index] = Adopt(value ?? throw new ArgumentNullException(nameof(value)));
        }

        public new DbProxyParameter this[string parameterName]
        {
            get => _items[IndexOfRequired(parameterName)];
            set => _items[IndexOfRequired(parameterName)] = Adopt(value ?? throw new ArgumentNullException(nameof(value)));
        }

        private DbProxyParameter Cast(object? value)
            => value is DbProxyParameter p ? Adopt(p) : throw new InvalidCastException(
                $"The DbProxyParameterCollection only accepts non-null DbProxyParameter objects, not {value?.GetType().Name ?? "null"} objects.");

        public DbProxyParameter Add(DbProxyParameter parameter)
        {
            _items.Add(Adopt(parameter ?? throw new ArgumentNullException(nameof(parameter))));
            return parameter;
        }

        public DbProxyParameter Add(string parameterName, DbType dbType) => Add(new DbProxyParameter(parameterName, dbType));
        public DbProxyParameter Add(string parameterName, DbType dbType, int size) => Add(new DbProxyParameter(parameterName, dbType, size));
        public DbProxyParameter Add(string parameterName, DbType dbType, int size, string sourceColumn) => Add(new DbProxyParameter(parameterName, dbType, size, sourceColumn));
        public DbProxyParameter AddWithValue(string parameterName, object? value) => Add(new DbProxyParameter(parameterName, value));

        public override int Add(object value)
        {
            _items.Add(Cast(value));
            return _items.Count - 1;
        }

        public override void AddRange(Array values)
        {
            foreach (var v in values) _items.Add(Cast(v));
        }

        public override void Clear() => _items.Clear();
        public override bool Contains(object value) => value is DbProxyParameter p && _items.Contains(p);
        public override bool Contains(string value) => IndexOf(value) >= 0;
        public bool Contains(DbProxyParameter item) => _items.Contains(item);
        public override void CopyTo(Array array, int index) => ((ICollection)_items).CopyTo(array, index);
        public void CopyTo(DbProxyParameter[] array, int arrayIndex) => _items.CopyTo(array, arrayIndex);
        public override IEnumerator GetEnumerator() => _items.GetEnumerator();
        IEnumerator<DbProxyParameter> IEnumerable<DbProxyParameter>.GetEnumerator() => _items.GetEnumerator();
        protected override DbParameter GetParameter(int index) => _items[index];
        protected override DbParameter GetParameter(string parameterName) => _items[IndexOfRequired(parameterName)];
        public override int IndexOf(object value) => value is DbProxyParameter p ? _items.IndexOf(p) : -1;
        public int IndexOf(DbProxyParameter item) => _items.IndexOf(item);

        public override int IndexOf(string parameterName)
        {
            for (var i = 0; i < _items.Count; i++)
            {
                if (string.Equals(_items[i].ParameterName, parameterName, StringComparison.Ordinal)) return i;
            }
            var bare = TrimMarker(parameterName);
            for (var i = 0; i < _items.Count; i++)
            {
                if (string.Equals(TrimMarker(_items[i].ParameterName), bare, StringComparison.OrdinalIgnoreCase)) return i;
            }
            return -1;
        }

        private static string TrimMarker(string name)
            => name.Length > 0 && (name[0] == '@' || name[0] == ':' || name[0] == '$' || name[0] == '?') ? name.Substring(1) : name;

        private int IndexOfRequired(string parameterName)
        {
            var i = IndexOf(parameterName);
            if (i < 0) throw new IndexOutOfRangeException($"A parameter with ParameterName '{parameterName}' is not contained by this DbProxyParameterCollection.");
            return i;
        }

        public override void Insert(int index, object value) => _items.Insert(index, Cast(value));
        public void Insert(int index, DbProxyParameter item) => _items.Insert(index, Adopt(item ?? throw new ArgumentNullException(nameof(item))));
        public override void Remove(object value) => _items.Remove(Cast(value));
        public bool Remove(DbProxyParameter item) => _items.Remove(item);
        public override void RemoveAt(int index) => _items.RemoveAt(index);
        public override void RemoveAt(string parameterName) => _items.RemoveAt(IndexOfRequired(parameterName));
        protected override void SetParameter(int index, DbParameter value) => _items[index] = Cast(value);
        protected override void SetParameter(string parameterName, DbParameter value) => _items[IndexOfRequired(parameterName)] = Cast(value);
        void ICollection<DbProxyParameter>.Add(DbProxyParameter item) => Add(item);

        internal DbProxyParameter[] ToArray() => _items.ToArray();

        internal void CloneTo(DbProxyParameterCollection target)
        {
            foreach (var p in _items) target.Add(p.Clone());
        }

        internal static string Describe(object? value) => Convert.ToString(value, CultureInfo.InvariantCulture) ?? string.Empty;
    }
}
