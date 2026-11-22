// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import java.io.IOException;
import java.io.InputStream;

/** One HTTP request/response, independent of the HTTP stack (JDK HttpServer or a servlet container). */
public interface Exchange {
    String method();

    /** The request path without query string, e.g. "/dbproxy/v1/open". */
    String path();

    /** A request header, or null. */
    String header(String name);

    /** IP address of the peer that sent the request (the reverse proxy, when there is one). */
    String remoteAddress();

    /** True when the request arrived over TLS on this hop. */
    boolean isSecure();

    /** Declared request body length, or -1 when unknown. */
    long contentLength();

    InputStream body() throws IOException;

    void addHeader(String name, String value);

    /** The HTTP stack's own request object (for hooks): HttpExchange or HttpServletRequest. */
    default Object nativeRequest() {
        return null;
    }

    /** Sends the status, Content-Type and body; ends the exchange. */
    void send(int status, String contentType, byte[] body) throws IOException;
}
