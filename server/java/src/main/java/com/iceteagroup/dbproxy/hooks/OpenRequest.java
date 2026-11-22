// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The client's open request as hooks see it; Before-handlers may change any of it (for example route to another target). */
public final class OpenRequest {
    private String targetName;
    private String userName;
    private String password;
    private final List<Map.Entry<String, String>> options = new ArrayList<>();
    private int connectTimeout;

    public OpenRequest(String targetName, String userName, String password, List<Map.Entry<String, String>> options, int connectTimeout) {
        this.targetName = targetName;
        this.userName = userName;
        this.password = password;
        if (options != null) this.options.addAll(options);
        this.connectTimeout = connectTimeout;
    }

    public String targetName() {
        return targetName;
    }

    /** Routes the session to another configured target. */
    public void setTargetName(String targetName) {
        this.targetName = targetName;
    }

    public String userName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }

    /** The database password sent by the client. Hooks must not log it. */
    public String password() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    /** Pass-through connection-string options (mutable; still checked against the target's allow-list). */
    public List<Map.Entry<String, String>> options() {
        return options;
    }

    /** Seconds (capped by the target's maxConnectTimeoutSeconds). */
    public int connectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(int connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    @Override
    public String toString() {
        return "OpenRequest[target=" + targetName + ", user=" + userName + "]";
    }
}
