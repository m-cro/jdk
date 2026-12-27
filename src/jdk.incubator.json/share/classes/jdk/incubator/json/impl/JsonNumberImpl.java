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

import java.util.Objects;

import jdk.incubator.json.JsonNumber;

/**
 * JsonNumber implementation class. Instances of this class are immutable.
 *
 * <p>A JSON number is represented by the range {@code [startOffset, endOffset)}
 * in {@code doc}. For a parsed instance, {@code doc} is the backing input JSON text.
 * For a factory-created instance, {@code doc} is {@code null} and {@code factoryText}
 * holds the validated JSON number text. If the JSON number contains a decimal point
 * and/or an exponent, their offsets are stored in {@code decimalOffset} and/or
 * {@code exponentOffset}. {@code -1} offset indicates it is absent.
 *
 * <p>{@code numString} lazily instantiates the JSON representation returned by
 * {@code toString()}. It preserves the original representation for a parsed value.
 *
 * <p>{@code longValue} and {@code doubleValue} are lazily computed and guarded by
 * volatile state bytes {@code longState} and {@code doubleState}.
 */
public final class JsonNumberImpl implements JsonNumber, JsonValueSupport {

    private static final byte UNSET = 0;
    private static final byte VALID = 1;
    private static final byte INVALID = 2;

    private static final long MULT_MIN_LIMIT = Long.MIN_VALUE / 10L;
    private static final int EXP_MIN_LIMIT = Integer.MIN_VALUE / 10;
    private static final long MAX_EXACT_DOUBLE_SIG = 1L << 53;

    private static final long[] POW10 = {
        1L,
        10L,
        100L,
        1_000L,
        10_000L,
        100_000L,
        1_000_000L,
        10_000_000L,
        100_000_000L,
        1_000_000_000L,
        10_000_000_000L,
        100_000_000_000L,
        1_000_000_000_000L,
        10_000_000_000_000L,
        100_000_000_000_000L,
        1_000_000_000_000_000L,
        10_000_000_000_000_000L,
        100_000_000_000_000_000L,
        1_000_000_000_000_000_000L
    };

    private static final double[] DOUBLE_POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11,
        1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22
    };

    private final char[] doc;
    private final int startOffset;
    private final int endOffset;
    private final int decimalOffset;
    private final int exponentOffset;
    private final boolean fromFactory;

    private final String factoryText;
    private String numString;
    private long longValue;
    private double doubleValue;
    private volatile byte longState;
    private volatile byte doubleState;

    public JsonNumberImpl(long num) {
        this.doc = null;
        this.fromFactory = true;
        this.factoryText = Long.toString(num);
        this.startOffset = 0;
        this.endOffset = factoryText.length();
        this.decimalOffset = -1;
        this.exponentOffset = -1;
        this.longValue = num;
        this.longState = VALID;
    }

    public JsonNumberImpl(double num) {
        String s = Double.toString(num);
        this.doc = null;
        this.fromFactory = true;
        this.startOffset = 0;
        this.endOffset = s.length();
        this.decimalOffset = s.indexOf('.');
        this.exponentOffset = s.indexOf('E');
        this.factoryText = s;
        this.doubleValue = num;
        this.doubleState = VALID;
    }

    private JsonNumberImpl(String num, int dec, int exp) {
        this.doc = null;
        this.fromFactory = true;
        this.startOffset = 0;
        this.endOffset = num.length();
        this.decimalOffset = dec;
        this.exponentOffset = exp;
        this.factoryText = num;
    }

    public JsonNumberImpl(char[] doc, boolean factory, int start, int end, int dec, int exp) {
        this.doc = doc;
        this.factoryText = null;
        fromFactory = factory;
        startOffset = start;
        endOffset = end;
        decimalOffset = dec;
        exponentOffset = exp;
    }

    @Override
    public int asInt() {
        byte state = longState;
        if (state == UNSET) {
            state = initLong();
        }
        if (state == VALID) {
            long l = longValue;
            int i = (int) l;
            if (i == l) {
                return i;
            }
        }
        throw Utils.composeError(this, toString() + " cannot be represented as an int.");
    }

    @Override
    public long asLong() {
        byte state = longState;
        if (state == UNSET) {
            state = initLong();
        }
        if (state == VALID) {
            return longValue;
        }
        throw Utils.composeError(this, toString() + " cannot be represented as a long.");
    }

    @Override
    public double asDouble() {
        byte state = doubleState;
        if (state == UNSET) {
            state = initDouble();
        }
        if (state == VALID) {
            return doubleValue;
        }
        throw Utils.composeError(this, toString() + " cannot be represented as a double.");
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
        String s = factoryText != null ? factoryText : numString;
        if (s == null) {
            s = new String(doc, startOffset, endOffset - startOffset);
            numString = s;
        }
        return s;
    }

    void appendTo(StringBuilder sb) {
        String s = factoryText != null ? factoryText : numString;
        if (s != null) {
            sb.append(s);
        } else {
            sb.append(doc, startOffset, endOffset - startOffset);
        }
    }

    private synchronized byte initLong() {
        byte state = longState;
        if (state != UNSET) {
            return state;
        }
        state = computeLong() ? VALID : INVALID;
        longState = state;
        return state;
    }

    private synchronized byte initDouble() {
        byte state = doubleState;
        if (state != UNSET) {
            return state;
        }
        state = computeDouble() ? VALID : INVALID;
        doubleState = state;
        return state;
    }

    private boolean computeLong() {
        char[] d = doc != null ? doc : factoryText.toCharArray();
        int start = startOffset;
        int end = endOffset;
        int dec = decimalOffset;
        int expOff = exponentOffset;

        boolean negative = d[start] == '-';
        int digitsStart = negative ? start + 1 : start;

        if (dec == -1 && expOff == -1) {
            // Accumulate plain integers as negative values so that Long.MIN_VALUE fits.
            long acc = 0;
            for (int i = digitsStart; i < end; i++) {
                int digit = d[i] - '0';
                if (acc < MULT_MIN_LIMIT) {
                    return false;
                }
                acc *= 10;
                if (acc < Long.MIN_VALUE + digit) {
                    return false;
                }
                acc -= digit;
            }
            if (!negative) {
                if (acc == Long.MIN_VALUE) {
                    return false;
                }
                acc = -acc;
            }
            longValue = acc;
            return true;
        }

        // Decimal or exponent exists, derive value from sig * 10^power
        int sigEnd = expOff == -1 ? end : expOff;
        int fracLen = dec == -1 ? 0 : sigEnd - dec - 1;
        int strippedZeros = 0;

        // Remove trailing zeros from the significand and compensate in the power.
        while (sigEnd > digitsStart) {
            char c = d[sigEnd - 1];
            if (c == '0') {
                sigEnd--;
                strippedZeros++;
            } else if (c == '.') {
                sigEnd--;
            } else {
                break;
            }
        }

        // A zero significand represents zero regardless of exponent size.
        if (sigEnd == digitsStart) {
            longValue = 0L;
            return true;
        }

        int exp = 0;
        if (expOff != -1) {
            int ei = expOff + 1;
            boolean expNeg = false;
            char ec = d[ei];
            if (ec == '-') {
                expNeg = true;
                ei++;
            } else if (ec == '+') {
                ei++;
            }
            int eacc = 0;
            for (; ei < end; ei++) {
                int digit = d[ei] - '0';
                if (eacc < EXP_MIN_LIMIT) {
                    return false;
                }
                eacc *= 10;
                if (eacc < Integer.MIN_VALUE + digit) {
                    return false;
                }
                eacc -= digit;
            }
            if (!expNeg) {
                if (eacc == Integer.MIN_VALUE) {
                    return false;
                }
                eacc = -eacc;
            }
            exp = eacc;
        }

        // Trailing zeros were stripped so sig % 10 != 0; any negative power is non-integral
        // and any power > 18 overflows long.
        long power = (long) exp - fracLen + strippedZeros;
        if (power < 0 || power > 18) {
            return false;
        }

        long acc = 0;
        for (int i = digitsStart; i < sigEnd; i++) {
            if (i == dec) {
                continue;
            }
            int digit = d[i] - '0';
            if (acc < MULT_MIN_LIMIT) {
                return false;
            }
            acc *= 10;
            if (acc < Long.MIN_VALUE + digit) {
                return false;
            }
            acc -= digit;
        }

        if (power > 0) {
            long scale = POW10[(int) power];
            if (acc < Long.MIN_VALUE / scale) {
                return false;
            }
            acc *= scale;
        }

        if (!negative) {
            if (acc == Long.MIN_VALUE) {
                return false;
            }
            acc = -acc;
        }
        longValue = acc;
        return true;
    }

    private boolean computeDouble() {
        char[] d = this.doc;
        if (d != null && endOffset - startOffset <= 40) {
            int start = startOffset;
            int end = endOffset;
            int dec = decimalOffset;
            int expOff = exponentOffset;
            boolean negative = d[start] == '-';
            int digitsStart = negative ? start + 1 : start;
            int sigEnd = expOff == -1 ? end : expOff;
            int fracLen = dec == -1 ? 0 : sigEnd - dec - 1;
            int strippedZeros = 0;

            while (sigEnd > digitsStart) {
                char c = d[sigEnd - 1];
                if (c == '0') {
                    sigEnd--;
                    strippedZeros++;
                } else if (c == '.') {
                    sigEnd--;
                } else {
                    break;
                }
            }

            if (sigEnd == digitsStart) {
                doubleValue = negative ? -0.0 : 0.0;
                return true;
            }

            long sig = 0;
            boolean ok = true;
            for (int i = digitsStart; i < sigEnd; i++) {
                if (i == dec) {
                    continue;
                }
                int digit = d[i] - '0';
                if (sig > (MAX_EXACT_DOUBLE_SIG - digit) / 10) {
                    ok = false;
                    break;
                }
                sig = sig * 10 + digit;
            }
            if (ok) {
                int exp = 0;
                if (expOff != -1) {
                    int ei = expOff + 1;
                    boolean expNeg = false;
                    char ec = d[ei];
                    if (ec == '-') {
                        expNeg = true;
                        ei++;
                    } else if (ec == '+') {
                        ei++;
                    }
                    for (; ei < end; ei++) {
                        exp = exp * 10 + (d[ei] - '0');
                        if (exp > 1000) {
                            ok = false;
                            break;
                        }
                    }
                    if (expNeg) {
                        exp = -exp;
                    }
                }
                if (ok) {
                    int power = exp - fracLen + strippedZeros;
                    if (power >= -22 && power <= 22) {
                        double v = (double) sig;
                        if (power > 0) {
                            v *= DOUBLE_POW10[power];
                        } else if (power < 0) {
                            v /= DOUBLE_POW10[-power];
                        }
                        doubleValue = negative ? -v : v;
                        return true;
                    }
                }
            }
        }
        double db = Double.parseDouble(toString());
        if (Double.isFinite(db)) {
            doubleValue = db;
            return true;
        }
        return false;
    }

    public static JsonNumber parseFactoryNumber(String num) {
        Objects.requireNonNull(num);
        int len = num.length();
        int start = 0;
        while (start < len && isJsonWhitespace(num.charAt(start))) {
            start++;
        }
        int end = len;
        while (end > start && isJsonWhitespace(num.charAt(end - 1))) {
            end--;
        }
        if (start == end) {
            return null;
        }
        int i = start;
        if (num.charAt(i) == '-') {
            i++;
            if (i == end) {
                return null;
            }
        }
        char c = num.charAt(i);
        if (c == '0') {
            i++;
        } else if (c >= '1' && c <= '9') {
            i++;
            while (i < end && isDigit(num.charAt(i))) {
                i++;
            }
        } else {
            return null;
        }
        int decOff = -1;
        int expOff = -1;
        if (i < end && num.charAt(i) == '.') {
            decOff = i - start;
            i++;
            if (i == end || !isDigit(num.charAt(i))) {
                return null;
            }
            i++;
            while (i < end && isDigit(num.charAt(i))) {
                i++;
            }
        }
        if (i < end && (num.charAt(i) == 'e' || num.charAt(i) == 'E')) {
            expOff = i - start;
            i++;
            if (i < end && (num.charAt(i) == '+' || num.charAt(i) == '-')) {
                i++;
            }
            if (i == end || !isDigit(num.charAt(i))) {
                return null;
            }
            i++;
            while (i < end && isDigit(num.charAt(i))) {
                i++;
            }
        }
        if (i != end) {
            return null;
        }
        String trimmed = (start == 0 && end == len) ? num : num.substring(start, end);
        return new JsonNumberImpl(trimmed, decOff, expOff);
    }

    private static boolean isJsonWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
