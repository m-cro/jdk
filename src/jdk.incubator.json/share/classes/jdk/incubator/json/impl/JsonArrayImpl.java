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

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.RandomAccess;

import jdk.incubator.json.JsonArray;
import jdk.incubator.json.JsonValue;

/**
 * JsonArray implementation class. Instances of this class are immutable.
 *
 * <p>For a parsed instance, {@code doc} is the backing input JSON
 * text and {@code offset} indicates the starting offset in {@code doc}.
 * For a factory-created instance, {@code doc} and {@code offset} are
 * {@code null} and {@code -1}, respectively.
 *
 * <p>{@code theValues} holds an immutable shallow copy of JSON values
 * parsed from the backing JSON text or supplied to the factory method.
 * {@code asList()} returns this immutable list.
 */
public final class JsonArrayImpl implements JsonArray, JsonValueSupport {

    public static final JsonArrayImpl EMPTY = new JsonArrayImpl(List.of(), -1, null, true);

    private final List<JsonValue> theValues;
    private final int offset;
    private final char[] doc;

    public JsonArrayImpl(List<? extends JsonValue> from) {
        this(from, -1, null);
    }

    public JsonArrayImpl(List<? extends JsonValue> from, int o, char[] d) {
        theValues = List.copyOf(from);
        offset = o;
        doc = d;
    }

    private JsonArrayImpl(List<JsonValue> trusted, int o, char[] d, boolean ignored) {
        theValues = trusted;
        offset = o;
        doc = d;
    }

    static JsonArrayImpl empty(int o, char[] d) {
        return new JsonArrayImpl(List.of(), o, d, true);
    }

    static JsonArrayImpl fromTrustedArray(JsonValue[] buf, int size, int o, char[] d) {
        List<JsonValue> list = switch (size) {
            case 0 -> List.of();
            case 1 -> List.of(buf[0]);
            case 2 -> List.of(buf[0], buf[1]);
            default -> new ImmutableArrayList(size == buf.length ? buf : Arrays.copyOf(buf, size));
        };
        return new JsonArrayImpl(list, o, d, true);
    }

    List<JsonValue> list() {
        return theValues;
    }

    private static final class ImmutableArrayList extends AbstractList<JsonValue> implements RandomAccess {
        private final JsonValue[] elements;

        ImmutableArrayList(JsonValue[] elements) {
            this.elements = elements;
        }

        @Override
        public JsonValue get(int index) {
            return elements[index];
        }

        @Override
        public int size() {
            return elements.length;
        }

        @Override
        public Object[] toArray() {
            return Arrays.copyOf(elements, elements.length, Object[].class);
        }
    }

    // Conversion override
    @Override
    public List<JsonValue> asList() {
        return theValues;
    }

    // Navigation overrides (on default) -> bypass the unmodifiable wrap
    @Override
    public JsonValue get(int index) {
        try {
            return theValues.get(index);
        } catch (IndexOutOfBoundsException _) {
            throw Utils.composeError(this, String.format(Locale.ROOT,
                "JsonArray index %d out of bounds for length %d.",
                index, theValues.size()));
        }
    }

    @Override
    public char[] doc() {
        return doc;
    }

    @Override
    public int offset() {
        return offset;
    }

    @Override
    public String toString() {
        return JsonGenerator.toCompactString(this);
    }
}
