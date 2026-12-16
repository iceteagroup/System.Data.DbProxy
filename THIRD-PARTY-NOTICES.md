# Third-party notices

DbProxy is Copyright (c) Ice Tea Group LLC and licensed under the MIT License (see [LICENSE](LICENSE)).

The Node.js and Java servers reproduce the schema information of the reference ADO.NET drivers. The files below were copied or
captured from those drivers and remain under their authors' copyright and licences; they do not carry the DbProxy
copyright header. The copyright lines are those of the driver packages used (NuGet metadata of the versions listed).

| Files | Taken from | Copyright | Licence |
|---|---|---|---|
| `server/node/src/providers/data/sqlclient-metadata.xml` (SqlClient's embedded `SqlMetaData.xml`), `server/node/src/providers/data/sqlclient-schema.json` | Microsoft.Data.SqlClient 7.1.2 | © Microsoft Corporation. All rights reserved. | MIT |
| `server/node/src/providers/data/npgsql-datasourceinformation.json`, `npgsql-type-mappings.json`, `npgsql-reservedwords.json`; `server/node/src/providers/pg-datatypes.js` (Npgsql's type-loading SQL verbatim, and its `GetDataTypes` and `ToNpgsqlDbType` logic ported to JavaScript; the file carries the DbProxy header and names its source) | Npgsql 11.0.0 | Copyright 2026 © The Npgsql Development Team | PostgreSQL |
| `server/node/src/providers/data/mysqlconnector-schema.json` | MySqlConnector 3.0.0 | Copyright 2016–2026 Bradley Grainger | MIT |
| `server/java/src/main/resources/com/iceteagroup/dbproxy/provider/sqlserver/SqlClientMetaData.xml` (SqlClient's embedded `SqlMetaData.xml`) | Microsoft.Data.SqlClient 7.1.2 | © Microsoft Corporation. All rights reserved. | MIT |
| `server/java/src/main/java/com/iceteagroup/dbproxy/provider/mysql/MySchemaCollections.java` (generated from `SchemaProvider.g.cs` and `SchemaProvider.cs`: collection definitions and reserved words) | MySqlConnector 3.0.0 | Copyright 2016–2026 Bradley Grainger | MIT |
| `server/node/src/providers/data/odpnet-schema.json`, `server/java/src/main/resources/com/iceteagroup/dbproxy/provider/oracle/odpnet-schema.json` (output of `OracleConnection.GetSchema` for the collections MetaDataCollections, Restrictions, DataTypes, DataSourceInformation and ReservedWords, recorded by calling the public API against Oracle Database 23ai Free; ODP.NET itself was not decompiled or copied) | Oracle.ManagedDataAccess.Core 23.26.401 | Copyright © 2026, Oracle and/or its affiliates | Oracle Free Distribution, Hosting, and Use Terms and Conditions (the package's `LICENSE.txt`) |

The Java server's MySQL emulation (`server/java/src/main/java/com/iceteagroup/dbproxy/provider/mysql/`) also
translates parts of MySqlConnector's code to Java — its SQL parser and statement preparer, parameter literals, column
readers and type tables — and `NetDecimal.java` there follows the decimal parsing of the .NET runtime
(`Utf8Parser`, `Number.TryNumberToDecimal`; Copyright (c) .NET Foundation and Contributors, MIT). Those files carry the
DbProxy header and name their sources; the MIT licence text below applies to the translated parts.

The other databases' drivers are used as dependencies (NuGet, npm, Maven) under their own licences and are not
redistributed in this repository. For Oracle these are ODP.NET (`Oracle.ManagedDataAccess.Core`, NuGet; Oracle Free
Distribution, Hosting, and Use Terms and Conditions) for the client tests, the conformance suite and the ASP.NET Core
standalone host; node-oracledb (`oracledb`, npm; Apache-2.0 or UPL-1.0) for the Node.js server; and Oracle JDBC
(`com.oracle.database.jdbc:ojdbc11`, Maven Central; Oracle Free Use Terms and Conditions) for the Java server.

The Java server's jars carry the Java part of this list as `META-INF/THIRD-PARTY-NOTICES.md`
(`server/java/THIRD-PARTY-NOTICES.md`). Its standalone jar also bundles the SQLite, PostgreSQL, SQL Server and Oracle
JDBC drivers, listed with their licences in the jar's `META-INF/BUNDLED-COMPONENTS.txt`; it does not bundle MariaDB
Connector/J (LGPL-2.1), which users add themselves (docs/SERVER-JAVA.md).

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

## PostgreSQL License (Npgsql)

Permission to use, copy, modify, and distribute this software and its documentation for any purpose, without fee, and
without a written agreement is hereby granted, provided that the above copyright notice and this paragraph and the
following two paragraphs appear in all copies.

IN NO EVENT SHALL THE NPGSQL DEVELOPMENT TEAM BE LIABLE TO ANY PARTY FOR DIRECT, INDIRECT, SPECIAL, INCIDENTAL, OR
CONSEQUENTIAL DAMAGES, INCLUDING LOST PROFITS, ARISING OUT OF THE USE OF THIS SOFTWARE AND ITS DOCUMENTATION, EVEN IF
THE NPGSQL DEVELOPMENT TEAM HAS BEEN ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

THE NPGSQL DEVELOPMENT TEAM SPECIFICALLY DISCLAIMS ANY WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE. THE SOFTWARE PROVIDED HEREUNDER IS ON AN "AS IS"
BASIS, AND THE NPGSQL DEVELOPMENT TEAM HAS NO OBLIGATIONS TO PROVIDE MAINTENANCE, SUPPORT, UPDATES, ENHANCEMENTS, OR
MODIFICATIONS.
