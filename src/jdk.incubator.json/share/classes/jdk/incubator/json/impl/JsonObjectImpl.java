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

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.BiConsumer;

import jdk.incubator.json.JsonObject;
import jdk.incubator.json.JsonValue;

/**
 * JsonObject implementation class. Instances of this class are immutable.
 *
 * <p>For a parsed instance, {@code doc} is the backing input JSON
 * text and {@code offset} indicates the starting offset in {@code doc}.
 * For a factory-created instance, {@code doc} and {@code offset} are
 * {@code null} and {@code -1}, respectively.
 *
 * <p>{@code theMembers} is a {@code SequencedMap} that preserves member
 * order. For a parsed instance, the member order follows the input JSON text.
 * For a factory-created instance, it retains the iteration order of the given
 * {@code Map}. {@code asMap()} returns an unmodifiable view of this map.
 */
public final class JsonObjectImpl implements JsonObject, JsonValueSupport {

    public static final JsonObjectImpl EMPTY = new JsonObjectImpl(CompactObjectMap.EMPTY, -1, null);

    private final Map<String, JsonValue> theMembers;
    private Map<String, JsonValue> unmodifiableView;
    private final int offset;
    private final char[] doc;

    public JsonObjectImpl(SequencedMap<String, JsonValue> map) {
        this(map, -1, null);
    }

    public JsonObjectImpl(SequencedMap<String, JsonValue> map, int o, char[] d) {
        theMembers = map;
        offset = o;
        doc = d;
    }

    JsonObjectImpl(CompactObjectMap map, int o, char[] d) {
        theMembers = map;
        unmodifiableView = map;
        offset = o;
        doc = d;
    }

    static JsonObjectImpl empty(int o, char[] d) {
        return new JsonObjectImpl(CompactObjectMap.EMPTY, o, d);
    }

    Map<String, JsonValue> rawMap() {
        return theMembers;
    }

    boolean isEmpty() {
        return theMembers.isEmpty();
    }

    int size() {
        return theMembers.size();
    }

    // Conversion override
    @Override
    public Map<String, JsonValue> asMap() {
        Map<String, JsonValue> view = unmodifiableView;
        if (view == null) {
            view = Collections.unmodifiableMap(theMembers);
            unmodifiableView = view;
        }
        return view;
    }

    // Navigation overrides (on default) -> bypass the unmodifiable wrap
    @Override
    public JsonValue get(String name) {
        Objects.requireNonNull(name);
        return switch (theMembers.get(name)) {
            case JsonValue jv -> jv;
            case null -> throw Utils.composeError(this,
                    "JsonObject member \"" + name + "\" does not exist.");
        };
    }

    @Override
    public Optional<JsonValue> tryGet(String name) {
        Objects.requireNonNull(name);
        return Optional.ofNullable(theMembers.get(name));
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

    static int spreadHash(int h) {
        return h ^ (h >>> 16);
    }

    static final class CompactObjectMap extends AbstractMap<String, JsonValue> {
        static final CompactObjectMap EMPTY =
                new CompactObjectMap(new String[0], new JsonValue[0], null);

        final String[] keys;
        final JsonValue[] values;
        private final int[] table;

        CompactObjectMap(String[] keys, JsonValue[] values, int[] table) {
            this.keys = keys;
            this.values = values;
            this.table = table;
        }

        @Override
        public int size() {
            return keys.length;
        }

        @Override
        public boolean isEmpty() {
            return keys.length == 0;
        }

        @Override
        public JsonValue get(Object key) {
            if (!(key instanceof String s)) {
                return null;
            }
            int idx = indexOf(s);
            return idx >= 0 ? values[idx] : null;
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String s && indexOf(s) >= 0;
        }

        private int indexOf(String key) {
            String[] k = this.keys;
            int[] t = this.table;
            if (t == null) {
                for (int i = 0; i < k.length; i++) {
                    if (k[i].equals(key)) {
                        return i;
                    }
                }
                return -1;
            }
            int mask = t.length - 1;
            int slot = spreadHash(key.hashCode()) & mask;
            while (true) {
                int entry = t[slot];
                if (entry == 0) {
                    return -1;
                }
                int idx = entry - 1;
                if (k[idx].equals(key)) {
                    return idx;
                }
                slot = (slot + 1) & mask;
            }
        }

        @Override
        public void forEach(BiConsumer<? super String, ? super JsonValue> action) {
            Objects.requireNonNull(action);
            String[] k = this.keys;
            JsonValue[] v = this.values;
            for (int i = 0; i < k.length; i++) {
                action.accept(k[i], v[i]);
            }
        }

        @Override
        public Set<Entry<String, JsonValue>> entrySet() {
            return new EntrySet();
        }

        private final class EntrySet extends AbstractSet<Entry<String, JsonValue>> {
            @Override
            public int size() {
                return keys.length;
            }

            @Override
            public boolean contains(Object o) {
                if (!(o instanceof Entry<?, ?> e) || !(e.getKey() instanceof String k)) {
                    return false;
                }
                int idx = indexOf(k);
                return idx >= 0 && Objects.equals(values[idx], e.getValue());
            }

            @Override
            public Iterator<Entry<String, JsonValue>> iterator() {
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < keys.length;
                    }

                    @Override
                    public Entry<String, JsonValue> next() {
                        int i = index;
                        if (i >= keys.length) {
                            throw new NoSuchElementException();
                        }
                        index = i + 1;
                        return new SimpleImmutableEntry<>(keys[i], values[i]);
                    }
                };
            }
        }
    }
}
