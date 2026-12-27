/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package jdk.incubator.json.impl;

import jdk.incubator.json.JsonArray;
import jdk.incubator.json.JsonValueException;
import jdk.incubator.json.JsonBoolean;
import jdk.incubator.json.JsonNull;
import jdk.incubator.json.JsonNumber;
import jdk.incubator.json.JsonObject;
import jdk.incubator.json.JsonString;
import jdk.incubator.json.JsonValue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Shared utilities for Json classes.
 */
public final class Utils {

    // Non instantiable
    private Utils() {}

    private static final String[] CONTROL_ESCAPES = new String[32];
    private static final byte[] HEX_DIGITS = new byte[128];

    static {
        for (int i = 0; i < 32; i++) {
            CONTROL_ESCAPES[i] = switch (i) {
                case '\b' -> "\\b";
                case '\f' -> "\\f";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                default -> String.format(Locale.ROOT, "\\u%04X", i);
            };
        }
        Arrays.fill(HEX_DIGITS, (byte) -1);
        for (int i = 0; i <= 9; i++) {
            HEX_DIGITS['0' + i] = (byte) i;
        }
        for (int i = 0; i < 6; i++) {
            HEX_DIGITS['a' + i] = (byte) (10 + i);
            HEX_DIGITS['A' + i] = (byte) (10 + i);
        }
    }

    static int hexDigit(char c) {
        return c < 128 ? HEX_DIGITS[c] : -1;
    }

    /*
     * Escapes a String to ensure it is a valid JSON String.
     * Backslash, double quote, and control chars are escaped.
     */
    public static String escape(String str) {
        int len = str.length();
        for (int i = 0; i < len; i++) {
            char c = str.charAt(i);
            if (c < 32 || c == '\\' || c == '"') {
                StringBuilder sb = new StringBuilder(len > Integer.MAX_VALUE - 16 ? len : len + 16);
                sb.append(str, 0, i);
                appendEscapedFrom(sb, str, i, len);
                return sb.toString();
            }
        }
        return str;
    }

    public static void appendEscaped(StringBuilder sb, String str) {
        appendEscapedFrom(sb, str, 0, str.length());
    }

    private static void appendEscapedFrom(StringBuilder sb, String str, int start, int len) {
        int runStart = start;
        for (int i = start; i < len; i++) {
            char c = str.charAt(i);
            if (c < 32) {
                if (i > runStart) {
                    sb.append(str, runStart, i);
                }
                sb.append(CONTROL_ESCAPES[c]);
                runStart = i + 1;
            } else if (c == '\\' || c == '"') {
                if (i > runStart) {
                    sb.append(str, runStart, i);
                }
                sb.append('\\').append(c);
                runStart = i + 1;
            }
        }
        if (len > runStart) {
            sb.append(str, runStart, len);
        }
    }

    public static JsonValueException composeError(JsonValue jv, String message) {
        return new JsonValueException(message +
                (jv instanceof JsonValueSupport jvs && jvs.doc() != null ? JsonPath.getValuePath(jvs) : ""));
    }

    // Use to compose an exception when casting to an incorrect type
    public static JsonValueException composeTypeError(JsonValue jv, Class<? extends JsonValue> expected) {
        var actual = switch (jv) {
            case JsonObject _ -> "JsonObject";
            case JsonArray _ -> "JsonArray";
            case JsonBoolean _ -> "JsonBoolean";
            case JsonNull _ -> "JsonNull";
            case JsonNumber _ -> "JsonNumber";
            case JsonString _ -> "JsonString";
        };
        return composeError(jv, actual + " is not a " + expected.getSimpleName() + ".");
    }

    static String getParsingPath(int offset, char[] doc, boolean structural) {
        return JsonPath.getParsingPath(offset, doc, structural);
    }

    // This class is responsible for creating the path produced by JsonValueException
    // and JsonParseException. As a result, the appropriate method should be used
    // as the path semantics differ between the two exception types.
    // Backtracks from the offset of the offending JSON element to the root.
    private static final class JsonPath {
        private final int offset;
        private final char[] doc;
        // Tracked and incremented during path creation
        private int line;
        private int pos;

        private JsonPath(int offset, char[] doc) {
            this.offset = offset;
            this.doc = doc;
        }

        // JsonParseException path produces a contextual path which may not always lead to a primitive
        // value, but can occur in the structure itself. The offsets in the exception
        // message should ultimately be derived from the parser state.
        private static String getParsingPath(int offset, char[] doc, boolean structural) {
            var pathParts = new ArrayList<String>();
            // If we encounter an error within the structural state, but not within a value itself
            // we need to manually insert the brace otherwise backtracking skips it
            if (structural) {
                // Structural parsing cases
                if (doc[offset] == '[') {
                    pathParts.add("[");
                } else if (doc[offset] == '{') {
                    pathParts.add("{");
                }
            }
            return " Path: \"%s\".".formatted(new JsonPath(offset, doc).parseToRoot(pathParts));
        }

        // JsonValueException path produces a path that always leads to a value, and should provide
        // the correct line and pos positions derived from the JV itself
        private static String getValuePath(JsonValueSupport jvs) {
            var pathParts = new ArrayList<String>();
            var jp = new JsonPath(jvs.offset(), jvs.doc());
            var path = jp.parseToRoot(pathParts);
            // After path is produced, line and pos should be value bearing
            return String.format(Locale.ROOT,
                " Path: \"%s\". Location: line %d, position %d.",
                path, jp.line, jp.pos);
        }

        private String parseToRoot(List<String> pathParts) {
            toPath(offset, pathParts);
            // If no new line encountered, pos is the starting offset value
            if (line == 0) {
                pos = offset;
            }
            return String.join("", pathParts.reversed());
        }

        private void addLine(int curr) {
            line++;
            if (line == 1) {
                pos = offset - curr - 1;
            }
        }

        // List is populated upon completion. It contains the path
        // to the root in reverse order.
        private void toPath(int offset, List<String> pathParts) {
            // Walk past starting char and white space
            offset = walkWhitespace(offset - 1);
            // If offset is -1, we found the root and are finished
            while (offset > -1) {
                // Node case
                offset = switch (doc[offset]) {
                    // Does the actual appending
                    // Walks to the node's starting [ or {
                    case ',', '[' -> arrayNode(offset, pathParts);
                    case ':' -> objectNode(offset, pathParts);
                    default -> throw new InternalError();
                };
                offset = walkWhitespace(offset - 1);
            }
        }

        private int walkWhitespace(int offset) {
            while (offset >= 0) {
                var ws = switch (doc[offset]) {
                    case ' ', '\t', '\r' -> true;
                    case '\n' -> {
                        addLine(offset);
                        yield true;
                    }
                    default -> false;
                };
                if (!ws) {
                    break;
                }
                offset--;
            }
            return offset;
        }

        private boolean isEscaped(int quoteOffset) {
            int backslashes = 0;
            for (int i = quoteOffset - 1; i >= 0 && doc[i] == '\\'; i--) {
                backslashes++;
            }
            return (backslashes & 1) != 0;
        }

        // Backtracking from an element in a JsonArray either expects a ',' or '['
        // E.g. " [ val ... " or " [ foo, val "
        private int arrayNode(int offset, List<String> pathParts) {
            int aDepth = 0;
            int oDepth = 0;
            int values = 0;
            boolean inString = false;
            while (offset > 0) {
                var c = doc[offset];
                if (inString) {
                    if (c == '"' && !isEscaped(offset)) {
                        inString = false;
                    }
                } else {
                    if (c == '[') {
                        aDepth++;
                    } else if (c == ']') {
                        aDepth--;
                    } else if (c == '{') {
                        oDepth++;
                    } else if (c == '}') {
                        oDepth--;
                    } else if (c == ',' && aDepth == 0 && oDepth == 0) {
                        values++;
                    } else if (c == '"') {
                        inString = true;
                    } else if (c == '\n') {
                        addLine(offset);
                    }
                    if (aDepth > 0) {
                        break;
                    }
                }
                offset--;
            }
            pathParts.add('[' + String.valueOf(values));
            return offset;
        }

        // Unlike arrayNode, always expects a ':'
        // Regardless of value position, always preceded by a member name and colon
        private int objectNode(int offset, List<String> pathParts) {
            offset--; // Walk past ':'
            int depth = 0;
            int nameStart = 0;
            int nameEnd = 0;
            boolean inName = false;

            // Append member name first
            while (offset > 0) {
                var c = doc[offset];
                if (c == '"' && !inName) {
                    nameEnd = offset;
                    inName = true;
                } else if (c == '"' && !isEscaped(offset)) {
                    // Pre-escape check should not throw AIOOBE because guaranteed
                    // to have enclosing opening bracket
                    nameStart = offset + 1;
                    offset--; // Walk past quote
                    break;
                }
                offset--;
            }

            // Add the name
            pathParts.add('{' + new String(doc, nameStart, nameEnd - nameStart));

            boolean inString = false;
            // Move to parent offset
            while (offset > 0) {
                var c = doc[offset];
                if (inString) {
                    if (c == '"' && !isEscaped(offset)) {
                        inString = false;
                    }
                } else {
                    if (c == '{') {
                        depth++;
                    } else if (c == '}') {
                        depth--;
                    } else if (c == '"') {
                        inString = true;
                    } else if (c == '\n') {
                        addLine(offset);
                    }
                    if (depth > 0) {
                        break;
                    }
                }
                offset--;
            }
            return offset;
        }
    }
}
