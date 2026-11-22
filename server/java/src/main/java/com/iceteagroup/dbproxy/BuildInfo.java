// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** Version numbers filled in at build time (src/main/resources-filtered/com/iceteagroup/dbproxy/build.properties). */
public final class BuildInfo {
    /** Version of this server, e.g. {@code 1.0.0-preview.1}. */
    public static final String VERSION;

    /** Version of MariaDB Connector/J the server is built and tested with. */
    public static final String MARIADB_VERSION;

    static {
        var p = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("build.properties")) {
            if (in != null) p.load(in);
        } catch (IOException ignored) {
            // the defaults below apply
        }
        VERSION = unfiltered(p.getProperty("version"), "unknown");
        MARIADB_VERSION = unfiltered(p.getProperty("mariadb.version"), "3.5.11");
    }

    private static String unfiltered(String value, String fallback) {
        return value == null || value.isBlank() || value.startsWith("${") ? fallback : value.trim();
    }

    private BuildInfo() {
    }
}
