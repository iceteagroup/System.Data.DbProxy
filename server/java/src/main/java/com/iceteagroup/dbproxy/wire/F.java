// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

/** Field ids of request and response Structs (PROTOCOL.md 6; same numbering as the .NET WireTag.cs). */
public final class F {
    private F() {
    }

    // common request
    public static final int CONNECTION_ID = 1;
    public static final int TOKEN = 2;
    // numbered requests (PROTOCOL.md 5.4, capability "replay")
    public static final int SEQ = 100;
    public static final int ACK = 101;
    public static final int OPEN_NONCE = 102;
    // common response
    public static final int ERROR = 1;
    public static final int NOTICES = 2;

    // open request
    public static final int OPEN_TARGET = 3;
    public static final int OPEN_USER = 4;
    public static final int OPEN_PASSWORD = 5;
    public static final int OPEN_OPTIONS = 6;
    public static final int OPEN_CONNECT_TIMEOUT = 7;
    public static final int OPEN_PROTOCOL_VERSION = 8;
    public static final int OPEN_CAPABILITIES = 9;
    public static final int OPEN_CLIENT_NAME = 10;
    // open response
    public static final int OPEN_R_CONNECTION_ID = 3;
    public static final int OPEN_R_TOKEN = 4;
    public static final int OPEN_R_SERVER_VERSION = 5;
    public static final int OPEN_R_DATABASE = 6;
    public static final int OPEN_R_DATA_SOURCE = 7;
    public static final int OPEN_R_PROTOCOL_VERSION = 8;
    public static final int OPEN_R_CAPABILITIES = 9;
    public static final int OPEN_R_IDLE_TIMEOUT = 10;
    public static final int OPEN_R_PROVIDER = 11;
    public static final int OPEN_R_DIALECT = 12;
    public static final int OPEN_R_LIMITS = 13;
    public static final int OPEN_R_SERVER_NAME = 14;

    // key/value struct
    public static final int KV_KEY = 1;
    public static final int KV_VALUE = 2;

    // dialect struct
    public static final int DIALECT_QUOTE_PREFIX = 1;
    public static final int DIALECT_QUOTE_SUFFIX = 2;
    public static final int DIALECT_PARAMETER_MARKER = 3;
    public static final int DIALECT_SUPPORTS_NAMED_PARAMETERS = 4;
    public static final int DIALECT_SUPPORTS_SAVEPOINTS = 5;
    public static final int DIALECT_CAN_CREATE_BATCH = 6;
    public static final int DIALECT_CATALOG_SEPARATOR = 7;
    public static final int DIALECT_SCHEMA_SEPARATOR = 8;

    // limits struct
    public static final int LIMIT_MAX_REQUEST_BYTES = 1;
    public static final int LIMIT_MAX_ROWS_PER_FETCH = 2;
    public static final int LIMIT_MAX_BYTES_PER_FETCH = 3;
    public static final int LIMIT_MAX_OPEN_READERS = 4;
    public static final int LIMIT_MAX_SESSIONS_PER_CLIENT = 5;
    public static final int LIMIT_MAX_SESSIONS = 6;
    public static final int LIMIT_MAX_COMMAND_TIMEOUT = 7;

    // change-database
    public static final int DATABASE = 3;

    // begin
    public static final int BEGIN_ISOLATION_LEVEL = 3;
    public static final int BEGIN_R_TRANSACTION_ID = 3;
    public static final int BEGIN_R_ISOLATION_LEVEL = 4;
    public static final int BEGIN_R_SUPPORTS_SAVEPOINTS = 5;

    // commit / rollback / savepoint
    public static final int TX_ID = 3;
    public static final int ROLLBACK_SAVEPOINT = 4;
    public static final int SAVEPOINT_NAME = 4;
    public static final int SAVEPOINT_ACTION = 5;

    // execute request
    public static final int EXEC_TRANSACTION_ID = 3;
    public static final int EXEC_COMMAND_TEXT = 4;
    public static final int EXEC_COMMAND_TYPE = 5;
    public static final int EXEC_COMMAND_TIMEOUT = 6;
    public static final int EXEC_PARAMETERS = 7;
    public static final int EXEC_MODE = 8;
    public static final int EXEC_BEHAVIOR = 9;
    public static final int EXEC_MAX_ROWS = 10;
    public static final int EXEC_MAX_BYTES = 11;
    public static final int EXEC_PREPARE = 12;
    // execute response
    public static final int EXEC_R_RECORDS_AFFECTED = 3;
    public static final int EXEC_R_OUTPUTS = 4;
    public static final int EXEC_R_SCALAR = 5;
    public static final int EXEC_R_READER_ID = 6;
    public static final int EXEC_R_RESULT = 7;

    // parameter struct
    public static final int PARAM_NAME = 1;
    public static final int PARAM_DIRECTION = 2;
    public static final int PARAM_DB_TYPE = 3;
    public static final int PARAM_SIZE = 4;
    public static final int PARAM_PRECISION = 5;
    public static final int PARAM_SCALE = 6;
    public static final int PARAM_IS_NULLABLE = 7;
    public static final int PARAM_VALUE = 8;
    public static final int PARAM_DATA_TYPE_NAME = 9;

    // output struct
    public static final int OUT_INDEX = 1;
    public static final int OUT_VALUE = 2;

    // fetch / next-result / close-reader / reader-schema requests
    public static final int READER_ID = 3;
    public static final int FETCH_MAX_ROWS = 4;
    public static final int FETCH_MAX_BYTES = 5;
    public static final int READER_SCHEMA_KIND = 4;
    // fetch response
    public static final int FETCH_R_ROWS = 3;
    public static final int FETCH_R_END_OF_RESULT = 4;
    public static final int FETCH_R_PENDING_ERROR = 5;
    // next-result response
    public static final int NEXT_R_HAS_RESULT = 3;
    public static final int NEXT_R_RESULT = 4;
    public static final int NEXT_R_RECORDS_AFFECTED = 5;
    public static final int NEXT_R_OUTPUTS = 6;
    // close-reader response
    public static final int CLOSE_R_RECORDS_AFFECTED = 3;
    public static final int CLOSE_R_OUTPUTS = 4;
    // reader-schema response
    public static final int SCHEMA_R_TABLE = 3;
    public static final int SCHEMA_R_COLUMNS = 4;

    // get-schema
    public static final int GET_SCHEMA_COLLECTION = 3;
    public static final int GET_SCHEMA_RESTRICTIONS = 4;
    public static final int GET_SCHEMA_R_TABLE = 3;

    // cancel
    public static final int CANCEL_MODE = 3;

    // result set struct
    public static final int RS_FIELDS = 1;
    public static final int RS_ROWS = 2;
    public static final int RS_END_OF_RESULT = 3;
    public static final int RS_HAS_ROWS = 4;
    public static final int RS_SCHEMA_TABLE = 5;
    public static final int RS_RECORDS_AFFECTED = 6;
    public static final int RS_VISIBLE_FIELD_COUNT = 7;
    public static final int RS_PENDING_ERROR = 8;

    // field struct
    public static final int FIELD_NAME = 1;
    public static final int FIELD_DATA_TYPE_NAME = 2;
    public static final int FIELD_TYPE = 3;
    public static final int FIELD_DYNAMIC_TYPE = 4;
    public static final int FIELD_TYPE_ERROR = 5;
    public static final int FIELD_DATA_TYPE_FROM_VALUE = 6;
    public static final int FIELD_PRECISION = 7;
    public static final int FIELD_SCALE = 8;

    // error struct
    public static final int ERR_KIND = 1;
    public static final int ERR_MESSAGE = 2;
    public static final int ERR_EXCEPTION_TYPE = 3;
    public static final int ERR_ERROR_CODE = 4;
    public static final int ERR_SQL_STATE = 5;
    public static final int ERR_NUMBER = 6;
    public static final int ERR_STATE = 7;
    public static final int ERR_CLASS = 8;
    public static final int ERR_SERVER = 9;
    public static final int ERR_PROCEDURE = 10;
    public static final int ERR_LINE_NUMBER = 11;
    public static final int ERR_IS_TRANSIENT = 12;
    public static final int ERR_ERRORS = 13;
    public static final int ERR_PROPERTIES = 14;

    // DbColumn struct
    public static final int COL_COLUMN_NAME = 1;
    public static final int COL_COLUMN_ORDINAL = 2;
    public static final int COL_COLUMN_SIZE = 3;
    public static final int COL_NUMERIC_PRECISION = 4;
    public static final int COL_NUMERIC_SCALE = 5;
    public static final int COL_DATA_TYPE = 6;
    public static final int COL_DATA_TYPE_NAME = 7;
    public static final int COL_ALLOW_DB_NULL = 8;
    public static final int COL_BASE_CATALOG_NAME = 9;
    public static final int COL_BASE_COLUMN_NAME = 10;
    public static final int COL_BASE_SCHEMA_NAME = 11;
    public static final int COL_BASE_SERVER_NAME = 12;
    public static final int COL_BASE_TABLE_NAME = 13;
    public static final int COL_IS_ALIASED = 14;
    public static final int COL_IS_AUTO_INCREMENT = 15;
    public static final int COL_IS_EXPRESSION = 16;
    public static final int COL_IS_HIDDEN = 17;
    public static final int COL_IS_IDENTITY = 18;
    public static final int COL_IS_KEY = 19;
    public static final int COL_IS_LONG = 20;
    public static final int COL_IS_READ_ONLY = 21;
    public static final int COL_IS_UNIQUE = 22;
    public static final int COL_UDT_ASSEMBLY_QUALIFIED_NAME = 23;
}
