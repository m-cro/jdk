/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import jdk.incubator.json.JsonArray;
import jdk.incubator.json.JsonObject;
import jdk.incubator.json.JsonValue;

/**
 * Generates JSON text for JsonValue, either for toString() or toDisplayString().
 */
public final class JsonGenerator {

    private static final int MAX_INDENT_BUF = 4096;

    private sealed interface StructureFrame
            permits ArrayListFrame, ArrayIterFrame, CompactObjectFrame, ObjectIterFrame {}

    private static final class ArrayListFrame implements StructureFrame {
        final List<JsonValue> list;
        final int size;
        final int depth;
        int index;

        ArrayListFrame(List<JsonValue> list, int size, int depth) {
            this.list = list;
            this.size = size;
            this.depth = depth;
        }
    }

    private static final class ArrayIterFrame implements StructureFrame {
        final Iterator<JsonValue> elements;
        final int depth;
        boolean hasEmitted;

        ArrayIterFrame(Iterator<JsonValue> elements, int depth) {
            this.elements = elements;
            this.depth = depth;
        }
    }

    private static final class CompactObjectFrame implements StructureFrame {
        final String[] keys;
        final JsonValue[] values;
        final int depth;
        int index;

        CompactObjectFrame(String[] keys, JsonValue[] values, int depth) {
            this.keys = keys;
            this.values = values;
            this.depth = depth;
        }
    }

    private static final class ObjectIterFrame implements StructureFrame {
        final Iterator<Map.Entry<String, JsonValue>> members;
        final int depth;
        boolean hasEmitted;

        ObjectIterFrame(Iterator<Map.Entry<String, JsonValue>> members, int depth) {
            this.members = members;
            this.depth = depth;
        }
    }

    // Generates JSON text for Json[Object|Array].toString()
    public static String toCompactString(JsonValue jv) {
        return generate(jv, "", false);
    }

    // Generates JSON text for Json.toDisplayString()
    public static String toDisplayString(JsonValue jv, String indent) {
        return generate(jv, indent, true);
    }

    private static String generate(JsonValue root, String indent, boolean isDisplay) {
        if (root instanceof JsonStringImpl js) {
            return js.toString();
        }
        if (root instanceof JsonNumberImpl jn) {
            return jn.toString();
        }
        if (root instanceof JsonBooleanImpl jb) {
            return jb.asBoolean() ? "true" : "false";
        }
        if (root instanceof JsonNullImpl) {
            return "null";
        }
        if (root instanceof JsonArrayImpl ja && ja.list().isEmpty()) {
            return "[]";
        }
        if (root instanceof JsonObjectImpl jo && jo.isEmpty()) {
            return "{}";
        }

        var sb = new StringBuilder(estimateCapacity(root));
        StructureFrame[] stack = new StructureFrame[8];
        int top = 0;
        String indentBuf = indent;

        StructureFrame first = enterValue(root, sb, 0, isDisplay);
        if (first != null) {
            stack[top++] = first;
        }

        while (top > 0) {
            StructureFrame frame = stack[top - 1];
            switch (frame) {
                case ArrayListFrame af -> {
                    int idx = af.index;
                    if (idx < af.size) {
                        af.index = idx + 1;
                        if (idx > 0) {
                            sb.append(',');
                            if (isDisplay) {
                                sb.append('\n');
                            }
                        }
                        if (isDisplay) {
                            indentBuf = appendIndent(sb, indent, indentBuf, af.depth + 1);
                        }
                        StructureFrame next = enterValue(af.list.get(idx), sb, af.depth + 1, isDisplay);
                        if (next != null) {
                            if (top == stack.length) {
                                stack = Arrays.copyOf(stack, top << 1);
                            }
                            stack[top++] = next;
                        }
                    } else {
                        indentBuf = closeStructure(sb, ']', indent, indentBuf, af.depth, isDisplay);
                        stack[--top] = null;
                    }
                }
                case CompactObjectFrame cf -> {
                    int idx = cf.index;
                    if (idx < cf.keys.length) {
                        cf.index = idx + 1;
                        if (idx > 0) {
                            sb.append(',');
                            if (isDisplay) {
                                sb.append('\n');
                            }
                        }
                        if (isDisplay) {
                            indentBuf = appendIndent(sb, indent, indentBuf, cf.depth + 1);
                        }
                        sb.append('"');
                        Utils.appendEscaped(sb, cf.keys[idx]);
                        sb.append('"').append(':');
                        if (isDisplay) {
                            sb.append(' ');
                        }
                        StructureFrame next = enterValue(cf.values[idx], sb, cf.depth + 1, isDisplay);
                        if (next != null) {
                            if (top == stack.length) {
                                stack = Arrays.copyOf(stack, top << 1);
                            }
                            stack[top++] = next;
                        }
                    } else {
                        indentBuf = closeStructure(sb, '}', indent, indentBuf, cf.depth, isDisplay);
                        stack[--top] = null;
                    }
                }
                case ObjectIterFrame of -> {
                    Iterator<Map.Entry<String, JsonValue>> members = of.members;
                    if (members.hasNext()) {
                        Map.Entry<String, JsonValue> entry = members.next();
                        if (of.hasEmitted) {
                            sb.append(',');
                            if (isDisplay) {
                                sb.append('\n');
                            }
                        } else {
                            of.hasEmitted = true;
                        }
                        if (isDisplay) {
                            indentBuf = appendIndent(sb, indent, indentBuf, of.depth + 1);
                        }
                        sb.append('"');
                        Utils.appendEscaped(sb, entry.getKey());
                        sb.append('"').append(':');
                        if (isDisplay) {
                            sb.append(' ');
                        }
                        StructureFrame next = enterValue(entry.getValue(), sb, of.depth + 1, isDisplay);
                        if (next != null) {
                            if (top == stack.length) {
                                stack = Arrays.copyOf(stack, top << 1);
                            }
                            stack[top++] = next;
                        }
                    } else {
                        indentBuf = closeStructure(sb, '}', indent, indentBuf, of.depth, isDisplay);
                        stack[--top] = null;
                    }
                }
                case ArrayIterFrame af -> {
                    Iterator<JsonValue> elements = af.elements;
                    if (elements.hasNext()) {
                        if (af.hasEmitted) {
                            sb.append(',');
                            if (isDisplay) {
                                sb.append('\n');
                            }
                        } else {
                            af.hasEmitted = true;
                        }
                        if (isDisplay) {
                            indentBuf = appendIndent(sb, indent, indentBuf, af.depth + 1);
                        }
                        StructureFrame next = enterValue(elements.next(), sb, af.depth + 1, isDisplay);
                        if (next != null) {
                            if (top == stack.length) {
                                stack = Arrays.copyOf(stack, top << 1);
                            }
                            stack[top++] = next;
                        }
                    } else {
                        indentBuf = closeStructure(sb, ']', indent, indentBuf, af.depth, isDisplay);
                        stack[--top] = null;
                    }
                }
            }
        }
        return sb.toString();
    }

    private static int estimateCapacity(JsonValue root) {
        if (root instanceof JsonArrayImpl ja) {
            return (int) Math.min(ja.list().size() * 16L + 16, 4096);
        }
        if (root instanceof JsonObjectImpl jo) {
            return (int) Math.min(jo.size() * 24L + 16, 4096);
        }
        return 64;
    }

    private static String appendIndent(StringBuilder sb, String indent, String indentBuf, int count) {
        int indentLen = indent.length();
        if (indentLen == 0 || count == 0) {
            return indentBuf;
        }
        if (count <= MAX_INDENT_BUF / indentLen) {
            int needed = count * indentLen;
            if (indentBuf.length() < needed) {
                int newLen = Math.min(MAX_INDENT_BUF, Math.max(needed, indentBuf.length() << 1));
                int repeats = (newLen + indentLen - 1) / indentLen;
                indentBuf = indent.repeat(repeats);
            }
            sb.append(indentBuf, 0, needed);
            return indentBuf;
        }
        sb.repeat(indent, count);
        return indentBuf;
    }

    private static String closeStructure(StringBuilder sb, char close, String indent,
                                         String indentBuf, int depth, boolean isDisplay) {
        if (isDisplay) {
            sb.append('\n');
            indentBuf = appendIndent(sb, indent, indentBuf, depth);
        }
        sb.append(close);
        return indentBuf;
    }

    private static StructureFrame enterValue(JsonValue jv, StringBuilder sb, int depth, boolean isDisplay) {
        if (jv instanceof JsonStringImpl js) {
            js.appendTo(sb);
            return null;
        }
        if (jv instanceof JsonNumberImpl jn) {
            jn.appendTo(sb);
            return null;
        }
        if (jv instanceof JsonBooleanImpl jb) {
            sb.append(jb.asBoolean() ? "true" : "false");
            return null;
        }
        if (jv instanceof JsonNullImpl) {
            sb.append("null");
            return null;
        }
        if (jv instanceof JsonArrayImpl ja) {
            List<JsonValue> list = ja.list();
            int size = list.size();
            if (size == 0) {
                sb.append("[]");
                return null;
            }
            sb.append('[');
            if (isDisplay) {
                sb.append('\n');
            }
            return new ArrayListFrame(list, size, depth);
        }
        if (jv instanceof JsonObjectImpl jo) {
            Map<String, JsonValue> raw = jo.rawMap();
            if (raw.isEmpty()) {
                sb.append("{}");
                return null;
            }
            sb.append('{');
            if (isDisplay) {
                sb.append('\n');
            }
            if (raw instanceof JsonObjectImpl.CompactObjectMap cm) {
                return new CompactObjectFrame(cm.keys, cm.values, depth);
            }
            return new ObjectIterFrame(raw.entrySet().iterator(), depth);
        }
        if (jv instanceof JsonArray ja) {
            Iterator<JsonValue> elements = ja.asList().iterator();
            if (!elements.hasNext()) {
                sb.append("[]");
                return null;
            }
            sb.append('[');
            if (isDisplay) {
                sb.append('\n');
            }
            return new ArrayIterFrame(elements, depth);
        }
        if (jv instanceof JsonObject jo) {
            Iterator<Map.Entry<String, JsonValue>> members = jo.asMap().entrySet().iterator();
            if (!members.hasNext()) {
                sb.append("{}");
                return null;
            }
            sb.append('{');
            if (isDisplay) {
                sb.append('\n');
            }
            return new ObjectIterFrame(members, depth);
        }
        sb.append(jv);
        return null;
    }

    // Instantiation is not allowed
    private JsonGenerator() {}
}
