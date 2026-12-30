/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mars.qraft.raft;

import java.net.InetAddress;

/**
 * An advertised peer address. Parsing never looks up host names.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
public record RaftAddress(String host, int port) {
    /** Accepts a host and decimal port, with brackets around IPv6 literals. */
    public static RaftAddress parse(String address) {
        int separator = address.lastIndexOf(':');
        if (separator < 1) throw new IllegalArgumentException("Expected host:port");
        String host = address.substring(0, separator);
        String number = address.substring(separator + 1);
        if (host.startsWith("[") && host.endsWith("]") && host.contains(":")) {
            host = InetAddress.ofLiteral(host.substring(1, host.length() - 1)).getHostAddress();
        } else if (!host.matches("[a-zA-Z0-9_][-a-zA-Z0-9_.]*")) {
            throw new IllegalArgumentException("Invalid host");
        }
        if (!number.matches("[0-9]+")) throw new IllegalArgumentException("Expected a decimal port");
        int port = Integer.parseInt(number);
        if (port > 65_535) throw new IllegalArgumentException("Port exceeds 65535");
        return new RaftAddress(host, port);
    }
}
