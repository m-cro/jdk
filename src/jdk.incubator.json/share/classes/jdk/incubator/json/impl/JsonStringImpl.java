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

import jdk.incubator.json.JsonString;

/**
 * JsonString implementation class. Instances of this class are immutable.
 *
 * <p>A JSON string is represented by the range {@code [startOffset, endOffset)}
 * in {@code doc}. The range always includes the opening and closing quotation
 * marks. For a parsed instance, {@code doc} is the backing input JSON text. For a
 * factory-created instance, it is a private character array containing the generated
 * JSON string.
 *
 * <p>{@code jsonStr} lazily instantiates the quoted and escaped JSON
 * representation returned by {@code toString()}. It preserves the original
 * representation for a parsed value. {@code value} lazily instantiates the
 * unquoted and unescaped Java string returned by {@code asString()}.
 *
 * <p>{@code hasEscape} indicates whether the represented JSON string contains
 * a JSON escape sequence.
 */
public final class JsonStringImpl implements JsonString, JsonValueSupport {

    private final char[] doc;
    private final int startOffset;
    private final int endOffset;
    private final boolean hasEscape;
    private final boolean fromFactory;

    // The String instance representing this JSON string for `toString()`.
    // It always conforms to JSON syntax. If created by parsing a JSON text,
    // it matches the original text exactly. If created via the factory method,
    // non-conformant characters are properly escaped.
    private String jsonStr;

    // The String instance returned by `asString()`. Escaped characters are unescaped.
    private final String factoryValue;
    private String value;

    public JsonStringImpl(String src) {
        this.doc = null;
        this.fromFactory = true;
        this.startOffset = -1;
        this.endOffset = -1;
        this.hasEscape = false;
        this.factoryValue = src;
    }

    public JsonStringImpl(char[] doc, boolean factory, int start, int end, boolean escape) {
        this.doc = doc;
        this.factoryValue = null;
        fromFactory = factory;
        startOffset = start;
        endOffset = end;
        hasEscape = escape;
    }

    @Override
    public String asString() {
        if (factoryValue != null) {
            return factoryValue;
        }
        String v = value;
        if (v == null) {
            v = unescape();
            value = v;
        }
        return v;
    }

    @Override
    public char[] doc() {
        return fromFactory ? null : doc;
    }

    @Override
    public int offset() {
        return fromFactory ? -1 : startOffset;
    }

    @Override
    public String toString() {
        String s = jsonStr;
        if (s == null) {
            if (fromFactory) {
                String v = asString();
                if (v.isEmpty()) {
                    s = "\"\"";
                } else {
                    StringBuilder sb = new StringBuilder(v.length() + 2);
                    sb.append('"');
                    Utils.appendEscaped(sb, v);
                    sb.append('"');
                    s = sb.toString();
                }
            } else {
                s = new String(doc, startOffset, endOffset - startOffset);
            }
            jsonStr = s;
        }
        return s;
    }

    void appendTo(StringBuilder sb) {
        String s = jsonStr;
        if (s != null) {
            sb.append(s);
        } else if (!fromFactory) {
            sb.append(doc, startOffset, endOffset - startOffset);
        } else {
            sb.append('"');
            Utils.appendEscaped(sb, asString());
            sb.append('"');
        }
    }

    /*
     * Provides the fully unescaped value with surrounding quotes trimmed.
     * This method fully unescapes 2 char sequences as well as U escape sequences.
     * As a result of un-escaping, the resultant String may not be JSON conformant.
     */
    private String unescape() {
        // If no escapes exist, produce directly without un-escaping
        if (!hasEscape) {
            int len = endOffset - startOffset - 2;
            if (len == 0) {
                return "";
            }
            String s = jsonStr;
            if (s != null) {
                return s.substring(1, s.length() - 1);
            }
            return new String(doc, startOffset + 1, len);
        }

        // Unescape any escape sequences that exist and build the new String value
        char[] d = this.doc;
        int runStart = startOffset + 1;
        int end = endOffset - 1;
        StringBuilder sb = new StringBuilder(end - runStart);
        for (int offset = runStart; offset < end; offset++) {
            if (d[offset] == '\\') {
                if (offset > runStart) {
                    sb.append(d, runStart, offset - runStart);
                }
                char c = d[++offset];
                switch (c) {
                    case '"', '\\', '/' -> {}
                    case 'b' -> c = '\b';
                    case 'f' -> c = '\f';
                    case 'n' -> c = '\n';
                    case 'r' -> c = '\r';
                    case 't' -> c = '\t';
                    case 'u' -> {
                        // The parser has already validated the hex digits.
                        c = (char) ((Utils.hexDigit(d[offset + 1]) << 12)
                                | (Utils.hexDigit(d[offset + 2]) << 8)
                                | (Utils.hexDigit(d[offset + 3]) << 4)
                                | Utils.hexDigit(d[offset + 4]));
                        offset += 4;
                    }
                }
                sb.append(c);
                runStart = offset + 1;
            }
        }
        if (end > runStart) {
            sb.append(d, runStart, end - runStart);
        }
        return sb.toString();
    }
}
