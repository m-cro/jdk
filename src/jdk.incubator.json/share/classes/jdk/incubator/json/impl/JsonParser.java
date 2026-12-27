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

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;

import jdk.incubator.json.JsonParseException;
import jdk.incubator.json.JsonString;
import jdk.incubator.json.JsonValue;

/**
 * Parses a JSON text char[] into a tree of JsonValues. JsonObject and JsonArray
 * nodes create their data structures which maintain the connection to children.
 * JsonNumber and JsonString contain only a start and end offset, which
 * are used to lazily procure their underlying value/string on demand.
 */
public final class JsonParser {

    private static final int KEY_CACHE_SIZE = 256;
    private static final int KEY_CACHE_MASK = KEY_CACHE_SIZE - 1;
    private static final int KEY_CACHE_MAX_LEN = 64;
    private static final int LINEAR_OBJECT_LIMIT = 8;
    private static final int MAX_PROBES = 64;

    // Access to the underlying JSON contents
    private final char[] doc;
    // Lazily initialized for member names with escape sequences
    private StringBuilder sb;
    // Lazily initialized direct-mapped cache for unescaped member names
    private String[] keyCache;
    private int[] keyHashes;
    // Current cursor position during parsing
    private int cursorPos;
    // For exception message on failure
    private int line;
    private int lineStart;

    // Lazily initialized LIFO stack for objects/arrays partially parsed
    private Container[] stack;
    private int depth;

    // Object/Array containers holding parsed child values
    private sealed interface Container permits ObjectContainer, ArrayContainer {}
    private static final class ObjectContainer implements Container {
        final int startOffset;
        String[] keys = new String[4];
        JsonValue[] values = new JsonValue[4];
        int[] table;
        int size;
        LinkedHashMap<String, JsonValue> fallback;
        String pendingName;
        int pendingIndex;

        ObjectContainer(int startOffset) {
            this.startOffset = startOffset;
        }

        boolean reserveKey(String name) {
            if (fallback != null) {
                if (fallback.containsKey(name)) {
                    return false;
                }
                pendingName = name;
                return true;
            }
            int s = size;
            if (table == null) {
                String[] k = keys;
                for (int i = 0; i < s; i++) {
                    if (k[i].equals(name)) {
                        return false;
                    }
                }
                if (s == k.length) {
                    int newCap = s << 1;
                    keys = Arrays.copyOf(k, newCap);
                    values = Arrays.copyOf(values, newCap);
                }
                if (s == LINEAR_OBJECT_LIMIT) {
                    if (!buildTable(32)) {
                        switchToFallback();
                        pendingName = name;
                        return true;
                    }
                    int slot = findInsertSlot(name);
                    if (slot < 0) {
                        switchToFallback();
                        pendingName = name;
                        return true;
                    }
                    table[slot] = s + 1;
                }
                keys[s] = name;
                values[s] = null;
                pendingIndex = s;
                size = s + 1;
                return true;
            }
            int[] t = table;
            String[] k = keys;
            int mask = t.length - 1;
            int slot = JsonObjectImpl.spreadHash(name.hashCode()) & mask;
            int probes = 0;
            while (true) {
                int entry = t[slot];
                if (entry == 0) {
                    break;
                }
                if (k[entry - 1].equals(name)) {
                    return false;
                }
                if (++probes > MAX_PROBES) {
                    switchToFallback();
                    if (fallback.containsKey(name)) {
                        return false;
                    }
                    pendingName = name;
                    return true;
                }
                slot = (slot + 1) & mask;
            }
            if (s == k.length) {
                int newCap = s << 1;
                keys = Arrays.copyOf(k, newCap);
                values = Arrays.copyOf(values, newCap);
            }
            if (s + 1 > (t.length >>> 1)) {
                if (!buildTable(t.length << 1)) {
                    switchToFallback();
                    pendingName = name;
                    return true;
                }
                slot = findInsertSlot(name);
                if (slot < 0) {
                    switchToFallback();
                    pendingName = name;
                    return true;
                }
                t = table;
            }
            keys[s] = name;
            values[s] = null;
            t[slot] = s + 1;
            pendingIndex = s;
            size = s + 1;
            return true;
        }

        void putPendingValue(JsonValue jv) {
            if (fallback != null) {
                fallback.putLast(pendingName, jv);
                pendingName = null;
            } else {
                values[pendingIndex] = jv;
            }
        }

        JsonObjectImpl finish(char[] doc) {
            if (fallback != null) {
                return new JsonObjectImpl(fallback, startOffset, doc);
            }
            int s = size;
            String[] k = (s == keys.length) ? keys : Arrays.copyOf(keys, s);
            JsonValue[] v = (s == values.length) ? values : Arrays.copyOf(values, s);
            return new JsonObjectImpl(new JsonObjectImpl.CompactObjectMap(k, v, table), startOffset, doc);
        }

        private boolean buildTable(int newCap) {
            int[] newTable = new int[newCap];
            int mask = newCap - 1;
            String[] k = keys;
            for (int i = 0; i < size; i++) {
                int slot = JsonObjectImpl.spreadHash(k[i].hashCode()) & mask;
                int probes = 0;
                while (newTable[slot] != 0) {
                    if (++probes > MAX_PROBES) {
                        return false;
                    }
                    slot = (slot + 1) & mask;
                }
                newTable[slot] = i + 1;
            }
            table = newTable;
            return true;
        }

        private int findInsertSlot(String name) {
            int[] t = table;
            int mask = t.length - 1;
            int slot = JsonObjectImpl.spreadHash(name.hashCode()) & mask;
            int probes = 0;
            while (t[slot] != 0) {
                if (++probes > MAX_PROBES) {
                    return -1;
                }
                slot = (slot + 1) & mask;
            }
            return slot;
        }

        private void switchToFallback() {
            int s = size;
            LinkedHashMap<String, JsonValue> map = LinkedHashMap.newLinkedHashMap(Math.max(s + 1, 16));
            for (int i = 0; i < s; i++) {
                map.putLast(keys[i], values[i]);
            }
            fallback = map;
            keys = null;
            values = null;
            table = null;
        }
    }

    private static final class ArrayContainer implements Container {
        final int startOffset;
        JsonValue[] elements = new JsonValue[4];
        int size;

        ArrayContainer(int startOffset) {
            this.startOffset = startOffset;
        }

        void add(JsonValue jv) {
            int s = size;
            JsonValue[] e = elements;
            if (s == e.length) {
                e = Arrays.copyOf(e, s << 1);
                elements = e;
            }
            e[s] = jv;
            size = s + 1;
        }

        JsonArrayImpl finish(char[] doc) {
            return JsonArrayImpl.fromTrustedArray(elements, size, startOffset, doc);
        }
    }

    public JsonParser(char[] doc) {
        this.doc = doc;
    }

    private void push(Container c) {
        Container[] st = stack;
        int d = depth;
        if (st == null) {
            st = new Container[8];
            stack = st;
        } else if (d == st.length) {
            st = Arrays.copyOf(st, d << 1);
            stack = st;
        }
        st[d] = c;
        depth = d + 1;
    }

    private StringBuilder sb() {
        StringBuilder b = this.sb;
        if (b == null) {
            b = new StringBuilder();
            this.sb = b;
        }
        return b;
    }

    // Parses the lone JsonValue root
    public JsonValue parseRoot() {
        depth = 0;
        char[] d = this.doc;
        int len = d.length;
        int rootStart = skipWhitespaces();
        JsonValue val = parseValueAt(rootStart);
        if (val != null) {
            checkAndSkipAfterValue(rootStart);
            if (cursorPos < len) {
                throw valueFailure(0, "Additional value(s) were found after the JSON Value");
            }
            return val;
        }

        JsonValue pending = null;
        boolean expectDelim = false;
        while (true) {
            Container top = stack[depth - 1];
            if (top instanceof ObjectContainer oc) {
                if (expectDelim) {
                    oc.putPendingValue(pending);
                    pending = null;
                    expectDelim = false;
                    int p = cursorPos;
                    if (p >= len) {
                        throw structureFailure(oc.startOffset, "JSON Object is not closed with a brace");
                    }
                    char c = d[p];
                    if (c == ',') {
                        cursorPos = p + 1;
                        skipWhitespaces();
                    } else if (c == '}') {
                        cursorPos = p + 1;
                        pending = oc.finish(d);
                        stack[--depth] = null;
                        checkAndSkipAfterValue(oc.startOffset);
                        if (depth == 0) {
                            break;
                        }
                        expectDelim = true;
                        continue;
                    } else {
                        throw structureFailure(oc.startOffset, "JSON Object is not closed with a brace");
                    }
                }
                while (true) {
                    int p = cursorPos;
                    if (p >= len) {
                        throw structureFailure(oc.startOffset, "JSON Object is not closed with a brace");
                    }
                    int nameStart = p;
                    String name = parseName(oc.startOffset);
                    int nameLine = line;
                    int nameLineStart = lineStart;
                    skipWhitespaces();
                    if (!charEquals(':')) {
                        throw structureFailure(oc.startOffset, "Expected a colon after the member name");
                    }
                    if (!oc.reserveKey(name)) {
                        throw failure(nameStart, nameLine, nameLineStart,
                            "Duplicate member name: \"" + Utils.escape(name) + "\" was already parsed",
                            oc.startOffset, true);
                    }
                    int vStart = skipWhitespaces();
                    JsonValue v = parseValueAt(vStart);
                    if (v == null) {
                        break;
                    }
                    checkAndSkipAfterValue(vStart);
                    oc.putPendingValue(v);
                    p = cursorPos;
                    if (p >= len) {
                        throw structureFailure(oc.startOffset, "JSON Object is not closed with a brace");
                    }
                    char c = d[p];
                    if (c == ',') {
                        cursorPos = p + 1;
                        skipWhitespaces();
                    } else if (c == '}') {
                        cursorPos = p + 1;
                        pending = oc.finish(d);
                        stack[--depth] = null;
                        checkAndSkipAfterValue(oc.startOffset);
                        if (depth == 0) {
                            if (cursorPos < len) {
                                throw valueFailure(0, "Additional value(s) were found after the JSON Value");
                            }
                            return pending;
                        }
                        expectDelim = true;
                        break;
                    } else {
                        throw structureFailure(oc.startOffset, "JSON Object is not closed with a brace");
                    }
                }
            } else {
                ArrayContainer ac = (ArrayContainer) top;
                if (expectDelim) {
                    ac.add(pending);
                    pending = null;
                    expectDelim = false;
                    int p = cursorPos;
                    if (p >= len) {
                        throw structureFailure(ac.startOffset, "JSON Array is not closed with a bracket");
                    }
                    char c = d[p];
                    if (c == ',') {
                        cursorPos = p + 1;
                        skipWhitespaces();
                    } else if (c == ']') {
                        cursorPos = p + 1;
                        pending = ac.finish(d);
                        stack[--depth] = null;
                        checkAndSkipAfterValue(ac.startOffset);
                        if (depth == 0) {
                            break;
                        }
                        expectDelim = true;
                        continue;
                    } else {
                        throw structureFailure(ac.startOffset, "JSON Array is not closed with a bracket");
                    }
                }
                while (true) {
                    int vStart = cursorPos;
                    JsonValue v = parseValueAt(vStart);
                    if (v == null) {
                        break;
                    }
                    checkAndSkipAfterValue(vStart);
                    ac.add(v);
                    int p = cursorPos;
                    if (p >= len) {
                        throw structureFailure(ac.startOffset, "JSON Array is not closed with a bracket");
                    }
                    char c = d[p];
                    if (c == ',') {
                        cursorPos = p + 1;
                        skipWhitespaces();
                    } else if (c == ']') {
                        cursorPos = p + 1;
                        pending = ac.finish(d);
                        stack[--depth] = null;
                        checkAndSkipAfterValue(ac.startOffset);
                        if (depth == 0) {
                            if (cursorPos < len) {
                                throw valueFailure(0, "Additional value(s) were found after the JSON Value");
                            }
                            return pending;
                        }
                        expectDelim = true;
                        break;
                    } else {
                        throw structureFailure(ac.startOffset, "JSON Array is not closed with a bracket");
                    }
                }
            }
        }

        if (cursorPos < len) {
            throw valueFailure(0, "Additional value(s) were found after the JSON Value");
        }
        return pending;
    }

    /*
     * Parse any one of the JSON value types: object, array, number, string,
     * true, false, or null. Returns null if a non-empty object or array container
     * was pushed onto the stack.
     *      JSON-text = ws value ws
     * See https://datatracker.ietf.org/doc/html/rfc8259#section-3
     */
    private JsonValue parseValueAt(int start) {
        char[] d = this.doc;
        if (start >= d.length) {
            throw valueFailure(start, "Expected a JSON Object, Array, String, Number, Boolean, or Null");
        }

        return switch (d[start]) {
            case '{' -> {
                cursorPos = start + 1;
                int next = skipWhitespaces();
                if (next >= d.length) {
                    throw structureFailure(start, "JSON Object is not closed with a brace");
                }
                if (d[next] == '}') {
                    cursorPos = next + 1;
                    yield JsonObjectImpl.empty(start, d);
                }
                push(new ObjectContainer(start));
                yield null;
            }
            case '[' -> {
                cursorPos = start + 1;
                int next = skipWhitespaces();
                if (next >= d.length) {
                    throw structureFailure(start, "JSON Array is not closed with a bracket");
                }
                if (d[next] == ']') {
                    cursorPos = next + 1;
                    yield JsonArrayImpl.empty(start, d);
                }
                push(new ArrayContainer(start));
                yield null;
            }
            case '"' -> parseString();
            case 't' -> parseTrue();
            case 'f' -> parseFalse();
            case 'n' -> parseNull();
            // While JSON Number does not support leading '+', '.', or 'e'
            // we still accept, so that we can provide a better error message
            case '0', '1', '2', '3', '4', '5', '6', '7', '8', '9',
                 '-', '+', 'e', '.' -> parseNumber();
            default -> throw valueFailure(start, UNEXPECTED_VAL);
        };
    }

    // Validate the character immediately following a value and skip trailing whitespace.
    private void checkAndSkipAfterValue(int start) {
        char[] d = this.doc;
        int len = d.length;
        int p = this.cursorPos;
        if (p < len) {
            char c = d[p];
            if (c > ' ') {
                if (c != ']' && c != '}' && c != ',') {
                    throw valueFailure(start, "Unexpected content after JSON value");
                }
                return;
            }
            if (c == ' ') {
                p++;
                while (p < len && d[p] == ' ') {
                    p++;
                }
                this.cursorPos = p;
                if (p >= len || d[p] > ' ') {
                    return;
                }
            } else if (c == '\n') {
                line++;
                lineStart = ++p;
                this.cursorPos = p;
            } else if (c == '\t' || c == '\r') {
                this.cursorPos = p + 1;
            } else {
                throw valueFailure(start, "Unexpected content after JSON value");
            }
            skipWhitespaces();
        }
    }

    /*
     * Member name equality and storage in the map should be done with the
     * unescaped value.
     * See https://datatracker.ietf.org/doc/html/rfc8259#section-8.3
     */
    private String parseName(int objStart) {
        if (!charEquals('"')) {
            throw structureFailure(objStart, "Expecting a JSON Object member name");
        }
        char[] d = this.doc;
        int len = d.length;
        int start = this.cursorPos;
        int p = start;
        int h = 0;

        while (p < len) {
            char c = d[p];
            if (c == '"') {
                this.cursorPos = p + 1;
                return internKey(d, start, p - start, h);
            }
            if (c == '\\') {
                return parseNameEscaped(d, start, p, objStart);
            }
            if (c < ' ') {
                this.cursorPos = p;
                throw structureFailure(objStart, UNESCAPED_CONTROL_CODE);
            }
            h = 31 * h + c;
            p++;
        }
        this.cursorPos = p;
        throw structureFailure(objStart, UNCLOSED_STRING.formatted("JSON Object member name"));
    }

    private String internKey(char[] d, int start, int klen, int h) {
        if (klen == 0) {
            return "";
        }
        if (klen > KEY_CACHE_MAX_LEN) {
            return new String(d, start, klen);
        }
        String[] cache = keyCache;
        int[] hashes = keyHashes;
        if (cache == null) {
            cache = new String[KEY_CACHE_SIZE];
            hashes = new int[KEY_CACHE_SIZE];
            keyCache = cache;
            keyHashes = hashes;
        }
        int slot = JsonObjectImpl.spreadHash(h) & KEY_CACHE_MASK;
        String cached = cache[slot];
        if (cached != null && hashes[slot] == h && cached.length() == klen) {
            boolean match = true;
            for (int i = 0; i < klen; i++) {
                if (cached.charAt(i) != d[start + i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return cached;
            }
        }
        String s = new String(d, start, klen);
        cache[slot] = s;
        hashes[slot] = h;
        return s;
    }

    private String parseNameEscaped(char[] d, int start, int p, int objStart) {
        int len = d.length;
        StringBuilder b = sb();
        b.setLength(0);
        if (p > start) {
            b.append(d, start, p - start);
        }
        int runStart = p;
        while (p < len) {
            char c = d[p];
            if (c == '\\') {
                if (p > runStart) {
                    b.append(d, runStart, p - runStart);
                }
                if (++p >= len) {
                    break;
                }
                c = d[p];
                switch (c) {
                    case '"', '\\', '/' -> {}
                    case 'b' -> c = '\b';
                    case 'f' -> c = '\f';
                    case 'n' -> c = '\n';
                    case 'r' -> c = '\r';
                    case 't' -> c = '\t';
                    case 'u' -> {
                        this.cursorPos = p;
                        c = codeUnit(objStart, true);
                        p = this.cursorPos;
                    }
                    default -> {
                        this.cursorPos = p;
                        throw structureFailure(objStart,
                            UNRECOGNIZED_ESCAPE_SEQUENCE.formatted(formatChar(c)));
                    }
                }
                b.append(c);
                runStart = p + 1;
            } else if (c == '"') {
                if (p > runStart) {
                    b.append(d, runStart, p - runStart);
                }
                this.cursorPos = p + 1;
                String name = b.toString();
                b.setLength(0);
                return name;
            } else if (c < ' ') {
                this.cursorPos = p;
                throw structureFailure(objStart, UNESCAPED_CONTROL_CODE);
            }
            p++;
        }
        this.cursorPos = p;
        throw structureFailure(objStart, UNCLOSED_STRING.formatted("JSON Object member name"));
    }

    /*
     * The parsed JsonString will contain offsets correlating to the beginning
     * and ending quotation marks. All Unicode characters are allowed except the
     * following that require escaping: quotation mark, reverse solidus, and the
     * control characters (U+0000 through U+001F). Any character may be escaped
     * either through a Unicode escape sequence or two-char sequence.
     * See https://datatracker.ietf.org/doc/html/rfc8259#section-7
     */
    private JsonString parseString() {
        char[] d = this.doc;
        int len = d.length;
        int start = this.cursorPos;
        int p = start + 1;
        while (p < len) {
            char c = d[p];
            if (c == '"') {
                this.cursorPos = p + 1;
                return new JsonStringImpl(d, false, start, p + 1, false);
            }
            if (c == '\\') {
                return parseStringEscaped(d, start, p);
            }
            if (c < ' ') {
                this.cursorPos = p;
                throw valueFailure(start, UNESCAPED_CONTROL_CODE);
            }
            p++;
        }
        this.cursorPos = p;
        throw valueFailure(start, UNCLOSED_STRING.formatted("JSON String"));
    }

    private JsonString parseStringEscaped(char[] d, int start, int p) {
        int len = d.length;
        while (p < len) {
            char c = d[p];
            if (c == '\\') {
                if (++p >= len) {
                    break;
                }
                c = d[p];
                switch (c) {
                    case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                    case 'u' -> {
                        this.cursorPos = p;
                        skipUnicodeEscape(start, false);
                        p = this.cursorPos;
                    }
                    default -> {
                        this.cursorPos = p;
                        throw valueFailure(start,
                            UNRECOGNIZED_ESCAPE_SEQUENCE.formatted(formatChar(c)));
                    }
                }
            } else if (c == '"') {
                this.cursorPos = p + 1;
                return new JsonStringImpl(d, false, start, p + 1, true);
            } else if (c < ' ') {
                this.cursorPos = p;
                throw valueFailure(start, UNESCAPED_CONTROL_CODE);
            }
            p++;
        }
        this.cursorPos = p;
        throw valueFailure(start, UNCLOSED_STRING.formatted("JSON String"));
    }

    private JsonBooleanImpl parseTrue() {
        char[] d = this.doc;
        int start = this.cursorPos;
        if (start + 3 < d.length && d[start + 1] == 'r' && d[start + 2] == 'u' && d[start + 3] == 'e') {
            this.cursorPos = start + 4;
            return new JsonBooleanImpl(true, d, start);
        }
        this.cursorPos = start + 1;
        if (charEquals('r') && charEquals('u') && charEquals('e')) {
            return new JsonBooleanImpl(true, d, start);
        }
        throw valueFailure(start, UNEXPECTED_VAL);
    }

    private JsonBooleanImpl parseFalse() {
        char[] d = this.doc;
        int start = this.cursorPos;
        if (start + 4 < d.length && d[start + 1] == 'a' && d[start + 2] == 'l'
                && d[start + 3] == 's' && d[start + 4] == 'e') {
            this.cursorPos = start + 5;
            return new JsonBooleanImpl(false, d, start);
        }
        this.cursorPos = start + 1;
        if (charEquals('a') && charEquals('l') && charEquals('s')
                && charEquals('e')) {
            return new JsonBooleanImpl(false, d, start);
        }
        throw valueFailure(start, UNEXPECTED_VAL);
    }

    private JsonNullImpl parseNull() {
        char[] d = this.doc;
        int start = this.cursorPos;
        if (start + 3 < d.length && d[start + 1] == 'u' && d[start + 2] == 'l' && d[start + 3] == 'l') {
            this.cursorPos = start + 4;
            return new JsonNullImpl(d, start);
        }
        this.cursorPos = start + 1;
        if (charEquals('u') && charEquals('l') && charEquals('l')) {
            return new JsonNullImpl(d, start);
        }
        throw valueFailure(start, UNEXPECTED_VAL);
    }

    /*
     * The parsed JsonNumber contains offsets correlating to the first and last
     * allowed chars permitted in the JSON numeric grammar:
     *      number = [ minus ] int [ frac ] [ exp ]
     * See https://datatracker.ietf.org/doc/html/rfc8259#section-6
     */
    private JsonNumberImpl parseNumber() {
        char[] d = this.doc;
        int len = d.length;
        int start = this.cursorPos;
        int p = start;

        if (d[p] == '-') {
            p++;
            if (p >= len) {
                return parseNumberSlow(start);
            }
        }
        char c = d[p];
        if (c == '0') {
            p++;
        } else if (c >= '1' && c <= '9') {
            p++;
            while (p < len && (c = d[p]) >= '0' && c <= '9') {
                p++;
            }
        } else {
            return parseNumberSlow(start);
        }
        int decOff = -1;
        int expOff = -1;
        if (p < len && d[p] == '.') {
            decOff = p++;
            if (p >= len || (c = d[p]) < '0' || c > '9') {
                return parseNumberSlow(start);
            }
            p++;
            while (p < len && (c = d[p]) >= '0' && c <= '9') {
                p++;
            }
        }
        if (p < len && ((c = d[p]) == 'e' || c == 'E')) {
            expOff = p++;
            if (p < len && ((c = d[p]) == '+' || c == '-')) {
                p++;
            }
            if (p >= len || (c = d[p]) < '0' || c > '9') {
                return parseNumberSlow(start);
            }
            p++;
            while (p < len && (c = d[p]) >= '0' && c <= '9') {
                p++;
            }
        }
        if (p < len) {
            c = d[p];
            if (c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' || (c >= '0' && c <= '9')) {
                return parseNumberSlow(start);
            }
        }
        this.cursorPos = p;
        return new JsonNumberImpl(d, false, start, p, decOff, expOff);
    }

    private JsonNumberImpl parseNumberSlow(int start) {
        int decOff = -1;
        int expOff = -1;
        boolean sawZero = false;
        boolean havePart = false;
        boolean sawSign = false;
        this.cursorPos = start;

        endloop:
        for (; hasInput(); cursorPos++) {
            var c = doc[cursorPos];
            switch (c) {
                case '-' -> {
                    if ((cursorPos != start && expOff == -1) || havePart || sawSign) {
                        throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                    }
                    sawSign = true;
                }
                case '+' -> {
                    if (expOff == -1 || havePart || sawSign) {
                        throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                    }
                    sawSign = true;
                }
                case '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
                    if (decOff == -1 && expOff == -1 && sawZero) {
                        throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted('0'));
                    }
                    if (doc[cursorPos] == '0' && !havePart) {
                        sawZero = true;
                    }
                    havePart = true;
                }
                case '.' -> {
                    if (decOff != -1 || expOff != -1) {
                        throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                    } else {
                        if (!havePart) {
                            throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                        }
                        decOff = cursorPos;
                        havePart = false;
                    }
                }
                case 'e', 'E' -> {
                    if (expOff != -1) {
                        throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                    } else {
                        if (!havePart) {
                            throw valueFailure(start, INVALID_POSITION_IN_NUMBER.formatted(c));
                        }
                        expOff = cursorPos;
                        havePart = false;
                        sawSign = false;
                    }
                }
                default -> {
                    // break the loop for white space or invalid characters
                    break endloop;
                }
            }
        }
        if (!havePart) {
            throw valueFailure(start, "Input expected after '[.|e|E]'");
        }
        return new JsonNumberImpl(doc, false, start, cursorPos, decOff, expOff);
    }

    // Utility functions

    // Validates a Unicode escape sequence without decoding it
    private void skipUnicodeEscape(int start, boolean structural) {
        char[] d = this.doc;
        int p = this.cursorPos;
        if (p + 4 >= d.length) {
            throw failure("Invalid Unicode escape sequence. Expected four hex digits",
                    start, structural);
        }
        if (Utils.hexDigit(d[p + 1]) < 0) {
            cursorPos = p + 1;
            throw invalidHexDigit(d[p + 1], start, structural);
        }
        if (Utils.hexDigit(d[p + 2]) < 0) {
            cursorPos = p + 2;
            throw invalidHexDigit(d[p + 2], start, structural);
        }
        if (Utils.hexDigit(d[p + 3]) < 0) {
            cursorPos = p + 3;
            throw invalidHexDigit(d[p + 3], start, structural);
        }
        if (Utils.hexDigit(d[p + 4]) < 0) {
            cursorPos = p + 4;
            throw invalidHexDigit(d[p + 4], start, structural);
        }
        this.cursorPos = p + 4;
    }

    // Unescapes the Unicode escape sequence and produces a char
    private char codeUnit(int start, boolean structural) {
        char[] d = this.doc;
        int p = this.cursorPos;
        if (p + 4 >= d.length) {
            throw failure("Invalid Unicode escape sequence. Expected four hex digits",
                    start, structural);
        }
        int d1 = Utils.hexDigit(d[p + 1]);
        if (d1 < 0) {
            cursorPos = p + 1;
            throw invalidHexDigit(d[p + 1], start, structural);
        }
        int d2 = Utils.hexDigit(d[p + 2]);
        if (d2 < 0) {
            cursorPos = p + 2;
            throw invalidHexDigit(d[p + 2], start, structural);
        }
        int d3 = Utils.hexDigit(d[p + 3]);
        if (d3 < 0) {
            cursorPos = p + 3;
            throw invalidHexDigit(d[p + 3], start, structural);
        }
        int d4 = Utils.hexDigit(d[p + 4]);
        if (d4 < 0) {
            cursorPos = p + 4;
            throw invalidHexDigit(d[p + 4], start, structural);
        }
        this.cursorPos = p + 4;
        return (char) ((d1 << 12) | (d2 << 8) | (d3 << 4) | d4);
    }

    private JsonParseException invalidHexDigit(char c, int start, boolean structural) {
        return failure(
                "Invalid Unicode escape sequence. '%s' is not a hex digit".formatted(formatChar(c)),
                start, structural);
    }

    // Returns true if the parser has not yet reached the end of the text
    private boolean hasInput() {
        return cursorPos < doc.length;
    }

    // Walk to the next non-white space char from the current cursor position
    // see https://datatracker.ietf.org/doc/html/rfc8259#section-2
    private int skipWhitespaces() {
        char[] d = this.doc;
        int len = d.length;
        int p = this.cursorPos;
        while (p < len) {
            char c = d[p];
            if (c > ' ') {
                break;
            }
            if (c == ' ') {
                p++;
                while (p < len && d[p] == ' ') {
                    p++;
                }
                continue;
            }
            if (c == '\n') {
                line++;
                lineStart = p + 1;
                p++;
            } else if (c == '\t' || c == '\r') {
                p++;
            } else {
                break;
            }
        }
        this.cursorPos = p;
        return p;
    }

    // Returns true if within bounds and if the char at the current cursor position
    // is equivalent to the input one. If so, cursor position is incremented.
    private boolean charEquals(char c) {
        if (hasInput() && c == doc[cursorPos]) {
            cursorPos++;
            return true;
        }
        return false;
    }

    // To be thrown when a structure is incorrect, which derives the path from the enclosing structure itself
    private JsonParseException structureFailure(int start, String message) {
        return failure(cursorPos, line, lineStart, message, start, true);
    }

    // To be thrown when a "value" is incorrect, which derives the path from the value
    private JsonParseException valueFailure(int start, String message) {
        return failure(cursorPos, line, lineStart, message, start, false);
    }

    private JsonParseException failure(String message, int recentStart, boolean structural) {
        return failure(cursorPos, line, lineStart, message, recentStart, structural);
    }

    private JsonParseException failure(int off, int l, int ls, String message, int head, boolean structural) {
        // Non-revealing message does not produce input source String
        var pos = off - ls;
        var path = Utils.getParsingPath(head, doc, structural);
        return new JsonParseException(String.format(Locale.ROOT,
            "%s.%s Location: line %d, position %d.",
            message, path, l, pos), l, pos);
    }

    private static String formatChar(char c) {
        return c >= 0x21 && c <= 0x7E ? // Space is represented as "\u0020" for visibility
            Character.toString(c) :
            String.format(Locale.ROOT, "\\u%04X", (int)c);
    }

    // Parsing error messages ----------------------
    private static final String UNEXPECTED_VAL =
            "Unexpected value. Expected a JSON Object, Array, String, Number, Boolean, or Null";
    private static final String UNRECOGNIZED_ESCAPE_SEQUENCE =
            "Unrecognized escape sequence: \"\\%s\"";
    private static final String UNESCAPED_CONTROL_CODE =
            "Unescaped control code";
    private static final String UNCLOSED_STRING =
            "%s is not closed with a quotation mark";
    private static final String INVALID_POSITION_IN_NUMBER =
            "Invalid position of '%c' within JSON Number";
}
