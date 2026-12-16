# Third-party notices — DbProxy server (Java)

The DbProxy server for Java is Copyright (c) Ice Tea Group LLC and licensed under the MIT License (see LICENSE).
It reproduces the behaviour of the reference ADO.NET drivers; the material below comes from them and remains under
their authors' copyright and licences. (The repository-wide list is THIRD-PARTY-NOTICES.md at the repository root;
the drivers bundled into the standalone jar are listed in its META-INF/BUNDLED-COMPONENTS.txt.)

| Material | Taken from | Copyright | Licence |
|---|---|---|---|
| `com/iceteagroup/dbproxy/provider/sqlserver/SqlClientMetaData.xml` (SqlClient's embedded `SqlMetaData.xml`) | Microsoft.Data.SqlClient 7.1.2 | © Microsoft Corporation. All rights reserved. | MIT |
| `com.iceteagroup.dbproxy.provider.mysql.MySchemaCollections` (generated from `SchemaProvider.g.cs` and `SchemaProvider.cs`: collection definitions and reserved words) | MySqlConnector 3.0.0 | Copyright 2016–2026 Bradley Grainger | MIT |
| Parts of `com.iceteagroup.dbproxy.provider.mysql` translated to Java: SQL parser and statement preparer, parameter literals, column readers, type tables | MySqlConnector 3.0.0 | Copyright 2016–2026 Bradley Grainger | MIT |
| `com/iceteagroup/dbproxy/provider/oracle/odpnet-schema.json` (output of `OracleConnection.GetSchema` for MetaDataCollections, Restrictions, DataTypes, DataSourceInformation and ReservedWords, recorded through the public API; ODP.NET was not decompiled or copied) | Oracle.ManagedDataAccess.Core 23.26.401 | Copyright © 2026, Oracle and/or its affiliates | Oracle Free Distribution, Hosting, and Use Terms and Conditions |
| `com.iceteagroup.dbproxy.provider.mysql.NetDecimal` follows the decimal parsing of the .NET runtime (`Utf8Parser`, `Number.TryNumberToDecimal`) | .NET runtime | Copyright (c) .NET Foundation and Contributors | MIT |

## MIT License (Microsoft.Data.SqlClient, MySqlConnector, .NET runtime)

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
