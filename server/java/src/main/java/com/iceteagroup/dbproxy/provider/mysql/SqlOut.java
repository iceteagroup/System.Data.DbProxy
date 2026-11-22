// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The bytes of a COM_QUERY as MySqlConnector writes them: text in UTF-8, binary parameter values as raw bytes inside
 * {@code _binary'...'}.
 */
final class SqlOut {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final StringBuilder text = new StringBuilder();

    SqlOut append(CharSequence s) {
        text.append(s);
        return this;
    }

    SqlOut append(CharSequence s, int start, int end) {
        text.append(s, start, end);
        return this;
    }

    SqlOut append(char c) {
        text.append(c);
        return this;
    }

    SqlOut append(long v) {
        text.append(v);
        return this;
    }

    SqlOut append(Object v) {
        text.append(v);
        return this;
    }

    /** Raw bytes (not UTF-8 text). */
    SqlOut raw(byte[] b, int off, int len) {
        flushText();
        bytes.write(b, off, len);
        return this;
    }

    SqlOut raw(int b) {
        flushText();
        bytes.write(b);
        return this;
    }

    private void flushText() {
        if (text.length() > 0) {
            bytes.writeBytes(text.toString().getBytes(StandardCharsets.UTF_8));
            text.setLength(0);
        }
    }

    byte[] toBytes() {
        flushText();
        return bytes.toByteArray();
    }
}
