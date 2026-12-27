/*
 * Copyright (c) 1996, 2026, Oracle and/or its affiliates. All rights reserved.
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

package java.util.zip;

import java.io.OutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Objects;
import jdk.internal.util.ByteArrayLittleEndian;
import static java.util.zip.ZipConstants64.*;
import static java.util.zip.ZipEntry.isCENHeaderValid;
import static java.util.zip.ZipUtils.*;
import sun.nio.cs.UTF_8;

/**
 * This class implements an output stream filter for writing files in the
 * ZIP file format. Includes support for both compressed and uncompressed
 * entries.
 * <p> Unless otherwise noted, passing a {@code null} argument to a constructor
 * or method in this class will cause a {@link NullPointerException} to be
 * thrown.
 * <p> By default, the UTF-8 charset is used to encode entry names and comments.
 * {@link #ZipOutputStream(OutputStream, Charset)} may be be used to specify
 * an alternative charset.
 *
 * @author      David Connelly
 * @since 1.1
 */
public class ZipOutputStream extends DeflaterOutputStream implements ZipConstants {

    /**
     * Whether to use ZIP64 for ZIP files with more than 64k entries.
     * Until ZIP64 support in ZIP implementations is ubiquitous, this
     * system property allows the creation of ZIP files which can be
     * read by legacy ZIP implementations which tolerate "incorrect"
     * total entry count fields, such as the ones in jdk6, and even
     * some in jdk7.
     */
    private static final boolean inhibitZip64 =
        Boolean.getBoolean("jdk.util.zip.inhibitZip64");

    private static class XEntry {
        final ZipEntry entry;
        final long offset;
        final byte[] nameBytes;
        final byte[] commentBytes;
        final String commentRef;
        public XEntry(ZipEntry entry, long offset, byte[] nameBytes,
                      byte[] commentBytes, String commentRef) {
            this.entry = entry;
            this.offset = offset;
            this.nameBytes = nameBytes;
            this.commentBytes = commentBytes;
            this.commentRef = commentRef;
        }
    }

    private XEntry current;
    private ArrayList<XEntry> xentries = new ArrayList<>();
    private final byte[] headerBuf = new byte[128];
    private HashSet<String> names = new HashSet<>();
    private CRC32 crc = new CRC32();
    private long written = 0;
    private long locoff = 0;
    private byte[] comment;
    private int method = DEFLATED;
    private boolean finished;

    private boolean closed = false;

    private final ZipCoder zc;

    private static int version(ZipEntry e) throws ZipException {
        return switch (e.method) {
        case DEFLATED -> 20;
        case STORED   -> 10;
        default       -> throw new ZipException("unsupported compression method");
        };
    }

    /**
     * Checks to make sure that this stream has not been closed.
     */
    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Stream closed");
        }
    }

    /**
     * Compression method for uncompressed (STORED) entries.
     */
    public static final int STORED = ZipEntry.STORED;

    /**
     * Compression method for compressed (DEFLATED) entries.
     */
    public static final int DEFLATED = ZipEntry.DEFLATED;

    /**
     * Creates a new ZIP output stream using the UTF-8
     * {@link Charset charset} to encode entry names and comments.
     *
     * @param out the actual output stream
     */
    public ZipOutputStream(OutputStream out) {
        this(out, UTF_8.INSTANCE);
    }

    /**
     * Creates a new ZIP output stream using the specified
     * {@link Charset charset} to encode entry names and comments.
     *
     * @param out the actual output stream
     *
     * @param charset the {@linkplain java.nio.charset.Charset charset}
     *                to be used to encode entry names and comments
     *
     * @since 1.7
     */
    public ZipOutputStream(OutputStream out, Charset charset) {
        super(out, out != null ? new Deflater(Deflater.DEFAULT_COMPRESSION, true) : null);
        if (charset == null)
            throw new NullPointerException("charset is null");
        this.zc = ZipCoder.get(charset);
        usesDefaultDeflater = true;
    }

    /**
     * Sets the ZIP file comment. If {@code comment} is an empty string or
     * {@code null} then the output will have no ZIP file comment.
     *
     * @param     comment the comment string, or an empty string or null for no comment
     *
     * @throws    IllegalArgumentException if the length of the specified ZIP file
     *            comment is greater than 0xFFFF bytes or if the {@code comment}
     *            contains characters that cannot be mapped by the {@code Charset}
     *            used to encode entry names and comments
     */
    public void setComment(String comment) {
        byte[] bytes = null;
        if (comment != null) {
            bytes = zc.getBytes(comment);
            if (bytes.length > 0xffff) {
                throw new IllegalArgumentException("ZIP file comment too long");
            }
        }
        this.comment = bytes;
    }

    /**
     * Sets the default compression method for subsequent entries. This
     * default will be used whenever the compression method is not specified
     * for an individual ZIP file entry, and is initially set to DEFLATED.
     * @param     method the default compression method
     * @throws    IllegalArgumentException if the specified compression method
     *            is invalid
     */
    public void setMethod(int method) {
        if (method != DEFLATED && method != STORED) {
            throw new IllegalArgumentException("invalid compression method");
        }
        this.method = method;
    }

    /**
     * Sets the compression level for subsequent entries which are DEFLATED.
     * The default setting is DEFAULT_COMPRESSION.
     * @param     level the compression level (0-9)
     * @throws    IllegalArgumentException if the compression level is invalid
     */
    public void setLevel(int level) {
        def.setLevel(level);
    }

    /**
     * Begins writing a new ZIP file entry and positions the stream to the
     * start of the entry data. Closes the current entry if still active.
     * <p>
     * The default compression method will be used if no compression method
     * was specified for the entry. When writing a compressed (DEFLATED)
     * entry, and the compressed size has not been explicitly set with the
     * {@link ZipEntry#setCompressedSize(long)} method, then the compressed
     * size will be set to the actual compressed size after deflation.
     * <p>
     * The current time will be used if the entry has no set modification time.
     *
     * @apiNote When writing a directory entry, the STORED compression method
     * should be used and the size and CRC-32 values should be set to 0:
     *
     * {@snippet lang = "java":
     *     ZipEntry e = new ZipEntry(entryName);
     *     if (e.isDirectory()) {
     *         e.setMethod(ZipEntry.STORED);
     *         e.setSize(0);
     *         e.setCrc(0);
     *     }
     *     stream.putNextEntry(e);
     *}
     *
     * This allows optimal performance when processing directory entries.
     *
     * @param     e the ZIP entry to be written
     * @throws    ZipException if a ZIP format error has occurred
     * @throws    IOException if an I/O error has occurred
     */
    public void putNextEntry(ZipEntry e) throws IOException {
        ensureOpen();
        if (current != null) {
            closeEntry();       // close previous entry
        }
        if (e.xdostime == -1) {
            // by default, do NOT use extended timestamps in extra
            // data, for now.
            e.setTime(System.currentTimeMillis());
        }
        if (e.method == -1) {
            e.method = method;  // use default method
        }
        // store size, compressed size, and crc-32 in LOC header
        e.flag = 0;
        switch (e.method) {
        case DEFLATED:
            // If not set, store size, compressed size, and crc-32 in data
            // descriptor immediately following the compressed entry data.
            // Ignore the compressed size of a ZipEntry if it was implcitely set
            // while reading that ZipEntry from a  ZipFile or ZipInputStream because
            // we can't know the compression level of the source ZIP file/stream.
            if (e.size  == -1 || e.csize == -1 || e.crc   == -1 || !e.csizeSet) {
                e.flag = 8;
            }
            break;
        case STORED:
            // compressed size, uncompressed size, and crc-32 must all be
            // set for entries using STORED compression method
            if (e.size == -1) {
                e.size = e.csize;
            } else if (e.csize == -1) {
                e.csize = e.size;
            } else if (e.size != e.csize) {
                throw new ZipException(
                    "STORED entry where compressed != uncompressed size");
            }
            if (e.size == -1 || e.crc == -1) {
                throw new ZipException(
                    "STORED entry missing size, compressed size, or crc-32");
            }
            break;
        default:
            throw new ZipException("unsupported compression method");
        }
        // Verify that entry name and comment can be encoded
        byte[] nameBytes = checkEncodable(e.name, "unmappable character in ZIP entry name");
        String comment = e.comment;
        byte[] commentBytes = null;
        if (comment != null) {
            commentBytes = checkEncodable(comment, "unmappable character in ZIP entry comment");
        }
        if (! names.add(e.name)) {
            throw new ZipException("duplicate entry: " + e.name);
        }
        if (zc.isUTF8())
            e.flag |= USE_UTF8;
        // CEN header size + name length + comment length + extra length
        // should not exceed 65,535 bytes per the PKWare APP.NOTE
        // 4.4.10, 4.4.11, & 4.4.12.
        if (!isCENHeaderValid(e.name, e.extra, e.comment) ) {
            throw new ZipException("invalid CEN header (bad header size)");
        }
        current = new XEntry(e, written, nameBytes, commentBytes, comment);
        xentries.add(current);
        writeLOC(current);
    }

    // Throws ZipException if the given string cannot be encoded
    private byte[] checkEncodable(String str, String msg) throws ZipException {
        try {
            return zc.getBytes(str);
        } catch (IllegalArgumentException ex) {
            throw (ZipException) new ZipException(msg).initCause(ex);
        }
    }

    /**
     * Closes the current ZIP entry and positions the stream for writing
     * the next entry.
     * @throws    ZipException if a ZIP format error has occurred
     * @throws    IOException if an I/O error has occurred
     */
    public void closeEntry() throws IOException {
        ensureOpen();
        if (current != null) {
            try {
                ZipEntry e = current.entry;
                switch (e.method) {
                    case DEFLATED -> {
                        def.finish();
                        while (!def.finished()) {
                            deflate();
                        }
                        if ((e.flag & 8) == 0) {
                            // verify size, compressed size, and crc-32 settings
                            if (e.size != def.getBytesRead()) {
                                throw new ZipException(
                                    "invalid entry size (expected " + e.size +
                                    " but got " + def.getBytesRead() + " bytes)");
                            }
                            if (e.csize != def.getBytesWritten()) {
                                throw new ZipException(
                                    "invalid entry compressed size (expected " +
                                    e.csize + " but got " + def.getBytesWritten() + " bytes)");
                            }
                            if (e.crc != crc.getValue()) {
                                throw new ZipException(
                                    "invalid entry CRC-32 (expected 0x" +
                                    Long.toHexString(e.crc) + " but got 0x" +
                                    Long.toHexString(crc.getValue()) + ")");
                            }
                        } else {
                            e.size = def.getBytesRead();
                            e.csize = def.getBytesWritten();
                            e.crc = crc.getValue();
                            writeEXT(e);
                        }
                        def.reset();
                        written += e.csize;
                    }
                    case STORED -> {
                        // we already know that both e.size and e.csize are the same
                        if (e.size != written - locoff) {
                            throw new ZipException(
                                "invalid entry size (expected " + e.size +
                                " but got " + (written - locoff) + " bytes)");
                        }
                        if (e.crc != crc.getValue()) {
                            throw new ZipException(
                                "invalid entry crc-32 (expected 0x" +
                                Long.toHexString(e.crc) + " but got 0x" +
                                Long.toHexString(crc.getValue()) + ")");
                        }
                    }
                    default -> throw new ZipException("invalid compression method");
                }
                crc.reset();
                current = null;
            } catch (IOException e) {
                if (def.shouldFinish() && usesDefaultDeflater && !(e instanceof ZipException))
                    def.end();
                throw e;
            }
        }
    }

    /**
     * Writes an array of bytes to the current ZIP entry data. This method
     * will block until all the bytes are written.
     * @param     b the data to be written
     * @param     off the start offset in the data
     * @param     len the number of bytes that are written
     * @throws    ZipException if a ZIP file error has occurred
     * @throws    IOException if an I/O error has occurred
     */
    public synchronized void write(byte[] b, int off, int len)
        throws IOException
    {
        ensureOpen();
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) {
            return;
        }

        if (current == null) {
            throw new ZipException("no current ZIP entry");
        }
        ZipEntry entry = current.entry;
        switch (entry.method) {
            case DEFLATED -> super.write(b, off, len);
            case STORED -> {
                written += len;
                if (written - locoff > entry.size) {
                    throw new ZipException(
                        "attempt to write past end of STORED entry");
                }
                out.write(b, off, len);
            }
            default -> throw new ZipException("invalid compression method");
        }
        crc.update(b, off, len);
    }

    /**
     * Finishes writing the contents of the ZIP output stream without closing
     * the underlying stream. Use this method when applying multiple filters
     * in succession to the same output stream.
     * <p>
     * A ZipException will be thrown if the combined length, after encoding,
     * of the entry name, the extra field data, the entry comment and
     * {@linkplain #CENHDR CEN Header size}, exceeds 65,535 bytes.
     * @throws    ZipException if a ZIP file error has occurred
     * @throws    IOException if an I/O exception has occurred
     */
    public void finish() throws IOException {
        ensureOpen();
        if (finished) {
            return;
        }
        if (current != null) {
            closeEntry();
        }
        // write central directory
        long off = written;
        for (XEntry xentry : xentries)
            writeCEN(xentry);
        writeEND(off, written - off);
        finished = true;
    }

    /**
     * Closes the underlying stream and the stream being filtered after
     * the contents of the ZIP output stream are fully written.
     *
     * @throws    ZipException if a ZIP file error has occurred
     * @throws    IOException if an I/O error has occurred
     */
    public void close() throws IOException {
        if (!closed) {
            super.close();
            closed = true;
        }
    }

    /*
     * Writes local file (LOC) header for specified entry.
     */
    private void writeLOC(XEntry xentry) throws IOException {
        ZipEntry e = xentry.entry;
        byte[] nameBytes = xentry.nameBytes;
        int flag = e.flag;
        boolean hasZip64 = false;
        int elen = getExtraLen(e.extra);
        int ver;
        long crc, csize, size;

        if ((flag & 8) == 8) {
            ver = version(e);           // version needed to extract
            // store size, uncompressed size, and crc-32 in data descriptor
            // immediately following compressed entry data
            crc = 0;
            csize = 0;
            size = 0;
        } else {
            if (e.csize >= ZIP64_MAGICVAL || e.size >= ZIP64_MAGICVAL) {
                hasZip64 = true;
                ver = 45;               // ver 4.5 for zip64
                csize = ZIP64_MAGICVAL;
                size = ZIP64_MAGICVAL;
                elen += 20;             // headid(2) + size(2) + size(8) + csize(8)
            } else {
                ver = version(e);       // version needed to extract
                csize = e.csize;        // compressed size
                size = e.size;          // uncompressed size
            }
            crc = e.crc;                // crc-32
        }

        int elenEXTT = 0;         // info-zip extended timestamp
        int flagEXTT = 0;
        long umtime = -1;
        long uatime = -1;
        long uctime = -1;
        if (e.mtime != null) {
            elenEXTT += 4;
            flagEXTT |= EXTT_FLAG_LMT;
            umtime = fileTimeToUnixTime(e.mtime);
        }
        if (e.atime != null) {
            elenEXTT += 4;
            flagEXTT |= EXTT_FLAG_LAT;
            uatime = fileTimeToUnixTime(e.atime);
        }
        if (e.ctime != null) {
            elenEXTT += 4;
            flagEXTT |= EXTT_FLAT_CT;
            uctime = fileTimeToUnixTime(e.ctime);
        }
        boolean useNtfs = false;
        if (flagEXTT != 0) {
            // to use ntfs time if any m/a/ctime is beyond unixtime upper bound
            if (umtime > UPPER_UNIXTIME_BOUND ||
                uatime > UPPER_UNIXTIME_BOUND ||
                uctime > UPPER_UNIXTIME_BOUND) {
                useNtfs = true;
                elen += 36;                // NTFS time, total 36 bytes
            } else {
                elen += (elenEXTT + 5);    // headid(2) + size(2) + flag(1) + data
            }
        }

        byte[] buf = headerBuf;
        ByteArrayLittleEndian.setInt(buf, 0, (int) LOCSIG);
        ByteArrayLittleEndian.setUnsignedShort(buf, 4, ver);
        ByteArrayLittleEndian.setUnsignedShort(buf, 6, flag);
        ByteArrayLittleEndian.setUnsignedShort(buf, 8, e.method);
        ByteArrayLittleEndian.setInt(buf, 10, (int) e.xdostime);
        ByteArrayLittleEndian.setInt(buf, 14, (int) crc);
        ByteArrayLittleEndian.setInt(buf, 18, (int) csize);
        ByteArrayLittleEndian.setInt(buf, 22, (int) size);
        ByteArrayLittleEndian.setUnsignedShort(buf, 26, nameBytes.length);
        ByteArrayLittleEndian.setUnsignedShort(buf, 28, elen);
        writeBytes(buf, 0, LOCHDR);
        writeBytes(nameBytes, 0, nameBytes.length);

        int pos = 0;
        if (hasZip64) {
            ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_ZIP64);
            ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, 16);
            ByteArrayLittleEndian.setLong(buf, pos + 4, e.size);
            ByteArrayLittleEndian.setLong(buf, pos + 12, e.csize);
            pos += 20;
        }
        if (flagEXTT != 0) {
            if (useNtfs) {
                ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_NTFS);
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, 32);
                ByteArrayLittleEndian.setInt(buf, pos + 4, 0);        // reserved
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 8, 0x0001); // NTFS attr tag
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 10, 24);
                ByteArrayLittleEndian.setLong(buf, pos + 12, e.mtime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.mtime));
                ByteArrayLittleEndian.setLong(buf, pos + 20, e.atime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.atime));
                ByteArrayLittleEndian.setLong(buf, pos + 28, e.ctime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.ctime));
                pos += 36;
            } else {
                ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_EXTT);
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, elenEXTT + 1); // flag + data
                buf[pos + 4] = (byte) flagEXTT;
                pos += 5;
                if (e.mtime != null) {
                    ByteArrayLittleEndian.setInt(buf, pos, (int) umtime);
                    pos += 4;
                }
                if (e.atime != null) {
                    ByteArrayLittleEndian.setInt(buf, pos, (int) uatime);
                    pos += 4;
                }
                if (e.ctime != null) {
                    ByteArrayLittleEndian.setInt(buf, pos, (int) uctime);
                    pos += 4;
                }
            }
        }
        if (pos > 0) {
            writeBytes(buf, 0, pos);
        }
        writeExtra(e.extra);
        locoff = written;
    }

    /*
     * Writes extra data descriptor (EXT) for specified entry.
     */
    private void writeEXT(ZipEntry e) throws IOException {
        byte[] buf = headerBuf;
        ByteArrayLittleEndian.setInt(buf, 0, (int) EXTSIG);
        ByteArrayLittleEndian.setInt(buf, 4, (int) e.crc);
        if (e.csize >= ZIP64_MAGICVAL || e.size >= ZIP64_MAGICVAL) {
            ByteArrayLittleEndian.setLong(buf, 8, e.csize);
            ByteArrayLittleEndian.setLong(buf, 16, e.size);
            writeBytes(buf, 0, ZIP64_EXTHDR);
        } else {
            ByteArrayLittleEndian.setInt(buf, 8, (int) e.csize);
            ByteArrayLittleEndian.setInt(buf, 12, (int) e.size);
            writeBytes(buf, 0, EXTHDR);
        }
    }

    /**
     * Adds information about compatibility of file attribute information
     * to a version value.
     */
    private int versionMadeBy(ZipEntry e, int version) {
        return (e.externalFileAttributes < 0) ? version :
                VERSION_MADE_BY_BASE_UNIX | (version & 0xff);
    }

    /*
     * Write central directory (CEN) header for specified entry.
     * REMIND: add support for file attributes
     */
    private void writeCEN(XEntry xentry) throws IOException {
        ZipEntry e  = xentry.entry;
        int flag = e.flag;
        int version = version(e);
        long csize = e.csize;
        long size = e.size;
        long offset = xentry.offset;
        int elenZIP64 = 0;
        boolean hasZip64 = false;

        if (e.csize >= ZIP64_MAGICVAL) {
            csize = ZIP64_MAGICVAL;
            elenZIP64 += 8;              // csize(8)
            hasZip64 = true;
        }
        if (e.size >= ZIP64_MAGICVAL) {
            size = ZIP64_MAGICVAL;    // size(8)
            elenZIP64 += 8;
            hasZip64 = true;
        }
        if (xentry.offset >= ZIP64_MAGICVAL) {
            offset = ZIP64_MAGICVAL;
            elenZIP64 += 8;              // offset(8)
            hasZip64 = true;
        }
        byte[] nameBytes = xentry.nameBytes;
        int nlen = nameBytes.length;

        int elen = getExtraLen(e.extra);
        if (hasZip64) {
            elen += (elenZIP64 + 4);// + headid(2) + datasize(2)
        }

        int clen = 0;
        byte[] commentBytes = null;
        String comment = e.comment;
        if (comment != null) {
            commentBytes = (comment == xentry.commentRef) ? xentry.commentBytes : zc.getBytes(comment);
            clen = commentBytes.length;
        }

        // cen info-zip extended timestamp only outputs mtime
        // but set the flag for a/ctime, if present in loc
        int flagEXTT = 0;
        long umtime = -1;
        long uatime = -1;
        long uctime = -1;
        if (e.mtime != null) {
            flagEXTT |= EXTT_FLAG_LMT;
            umtime = fileTimeToUnixTime(e.mtime);
        }
        if (e.atime != null) {
            flagEXTT |= EXTT_FLAG_LAT;
            uatime = fileTimeToUnixTime(e.atime);
        }
        if (e.ctime != null) {
            flagEXTT |= EXTT_FLAT_CT;
            uctime = fileTimeToUnixTime(e.ctime);
        }
        boolean useNtfs = false;
        if (flagEXTT != 0) {
            // to use ntfs time if any m/a/ctime is beyond unixtime upper bound
            if (umtime > UPPER_UNIXTIME_BOUND ||
                uatime > UPPER_UNIXTIME_BOUND ||
                uctime > UPPER_UNIXTIME_BOUND) {
                useNtfs = true;
                elen += 36;         // NTFS time total 36 bytes
            } else {
                elen += 5;          // headid(2) + sz(2) + flag(1)
                if (e.mtime != null)
                    elen += 4;      // + mtime (4)
            }
        }

        // CEN header size + name length + comment length + extra length
        // should not exceed 65,535 bytes per the PKWare APP.NOTE
        // 4.4.10, 4.4.11, & 4.4.12.
        long headerSize = (long)CENHDR + nlen + clen + elen;
        if (headerSize > 0xFFFF ) {
            throw new ZipException("invalid CEN header (bad header size)");
        }

        int verNeeded = hasZip64 ? 45 : version;
        byte[] buf = headerBuf;
        ByteArrayLittleEndian.setInt(buf, 0, (int) CENSIG);
        ByteArrayLittleEndian.setUnsignedShort(buf, 4, versionMadeBy(e, verNeeded));
        ByteArrayLittleEndian.setUnsignedShort(buf, 6, verNeeded);
        ByteArrayLittleEndian.setUnsignedShort(buf, 8, flag);
        ByteArrayLittleEndian.setUnsignedShort(buf, 10, e.method);
        ByteArrayLittleEndian.setInt(buf, 12, (int) e.xdostime);
        ByteArrayLittleEndian.setInt(buf, 16, (int) e.crc);
        ByteArrayLittleEndian.setInt(buf, 20, (int) csize);
        ByteArrayLittleEndian.setInt(buf, 24, (int) size);
        ByteArrayLittleEndian.setUnsignedShort(buf, 28, nlen);
        ByteArrayLittleEndian.setUnsignedShort(buf, 30, elen);
        ByteArrayLittleEndian.setUnsignedShort(buf, 32, clen);
        ByteArrayLittleEndian.setUnsignedShort(buf, 34, 0);          // starting disk number
        ByteArrayLittleEndian.setUnsignedShort(buf, 36, 0);          // internal file attributes (unused)
        // extra file attributes, used for storing posix permissions etc.
        ByteArrayLittleEndian.setInt(buf, 38, e.externalFileAttributes > 0 ? e.externalFileAttributes << 16 : 0);
        ByteArrayLittleEndian.setInt(buf, 42, (int) offset);
        writeBytes(buf, 0, CENHDR);
        writeBytes(nameBytes, 0, nlen);

        // take care of EXTID_ZIP64 and EXTID_EXTT
        int pos = 0;
        if (hasZip64) {
            ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_ZIP64);
            ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, elenZIP64);
            pos += 4;
            if (size == ZIP64_MAGICVAL) {
                ByteArrayLittleEndian.setLong(buf, pos, e.size);
                pos += 8;
            }
            if (csize == ZIP64_MAGICVAL) {
                ByteArrayLittleEndian.setLong(buf, pos, e.csize);
                pos += 8;
            }
            if (offset == ZIP64_MAGICVAL) {
                ByteArrayLittleEndian.setLong(buf, pos, xentry.offset);
                pos += 8;
            }
        }
        if (flagEXTT != 0) {
            if (useNtfs) {
                ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_NTFS);
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, 32);
                ByteArrayLittleEndian.setInt(buf, pos + 4, 0);        // reserved
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 8, 0x0001); // NTFS attr tag
                ByteArrayLittleEndian.setUnsignedShort(buf, pos + 10, 24);
                ByteArrayLittleEndian.setLong(buf, pos + 12, e.mtime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.mtime));
                ByteArrayLittleEndian.setLong(buf, pos + 20, e.atime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.atime));
                ByteArrayLittleEndian.setLong(buf, pos + 28, e.ctime == null
                        ? WINDOWS_TIME_NOT_AVAILABLE : fileTimeToWinTime(e.ctime));
                pos += 36;
            } else {
                ByteArrayLittleEndian.setUnsignedShort(buf, pos, EXTID_EXTT);
                if (e.mtime != null) {
                    ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, 5); // flag + mtime
                    buf[pos + 4] = (byte) flagEXTT;
                    ByteArrayLittleEndian.setInt(buf, pos + 5, (int) umtime);
                    pos += 9;
                } else {
                    ByteArrayLittleEndian.setUnsignedShort(buf, pos + 2, 1); // flag only
                    buf[pos + 4] = (byte) flagEXTT;
                    pos += 5;
                }
            }
        }
        if (pos > 0) {
            writeBytes(buf, 0, pos);
        }

        writeExtra(e.extra);
        if (commentBytes != null) {
            writeBytes(commentBytes, 0, clen);
        }
    }

    /*
     * Writes end of central directory (END) header.
     */
    private void writeEND(long off, long len) throws IOException {
        boolean hasZip64 = false;
        long xlen = len;
        long xoff = off;
        if (xlen >= ZIP64_MAGICVAL) {
            xlen = ZIP64_MAGICVAL;
            hasZip64 = true;
        }
        if (xoff >= ZIP64_MAGICVAL) {
            xoff = ZIP64_MAGICVAL;
            hasZip64 = true;
        }
        int count = xentries.size();
        if (count >= ZIP64_MAGICCOUNT) {
            hasZip64 |= !inhibitZip64;
            if (hasZip64) {
                count = ZIP64_MAGICCOUNT;
            }
        }
        byte[] buf = headerBuf;
        int pos = 0;
        if (hasZip64) {
            long off64 = written;
            //zip64 end of central directory record
            ByteArrayLittleEndian.setInt(buf, pos, (int) ZIP64_ENDSIG);
            ByteArrayLittleEndian.setLong(buf, pos + 4, ZIP64_ENDHDR - 12);
            ByteArrayLittleEndian.setUnsignedShort(buf, pos + 12, 45);
            ByteArrayLittleEndian.setUnsignedShort(buf, pos + 14, 45);
            ByteArrayLittleEndian.setInt(buf, pos + 16, 0);          // number of this disk
            ByteArrayLittleEndian.setInt(buf, pos + 20, 0);          // central directory start disk
            ByteArrayLittleEndian.setLong(buf, pos + 24, xentries.size());
            ByteArrayLittleEndian.setLong(buf, pos + 32, xentries.size());
            ByteArrayLittleEndian.setLong(buf, pos + 40, len);
            ByteArrayLittleEndian.setLong(buf, pos + 48, off);

            //zip64 end of central directory locator
            ByteArrayLittleEndian.setInt(buf, pos + 56, (int) ZIP64_LOCSIG);
            ByteArrayLittleEndian.setInt(buf, pos + 60, 0);          // zip64 END start disk
            ByteArrayLittleEndian.setLong(buf, pos + 64, off64);
            ByteArrayLittleEndian.setInt(buf, pos + 72, 1);          // total number of disks (?)
            pos += ZIP64_ENDHDR + ZIP64_LOCHDR;
        }
        ByteArrayLittleEndian.setInt(buf, pos, (int) ENDSIG);
        ByteArrayLittleEndian.setUnsignedShort(buf, pos + 4, 0);     // number of this disk
        ByteArrayLittleEndian.setUnsignedShort(buf, pos + 6, 0);     // central directory start disk
        ByteArrayLittleEndian.setUnsignedShort(buf, pos + 8, count);
        ByteArrayLittleEndian.setUnsignedShort(buf, pos + 10, count);
        ByteArrayLittleEndian.setInt(buf, pos + 12, (int) xlen);
        ByteArrayLittleEndian.setInt(buf, pos + 16, (int) xoff);
        ByteArrayLittleEndian.setUnsignedShort(buf, pos + 20, comment != null ? comment.length : 0);
        pos += ENDHDR;
        writeBytes(buf, 0, pos);
        if (comment != null) {            // ZIP file comment
            writeBytes(comment, 0, comment.length);
        }
    }

    /*
     * Returns the length of extra data without EXTT and ZIP64.
     */
    private int getExtraLen(byte[] extra) {
        if (extra == null)
            return 0;
        int skipped = 0;
        int len = extra.length;
        int off = 0;
        while (off + 4 <= len) {
            int tag = get16(extra, off);
            int sz = get16(extra, off + 2);
            if (sz < 0 || (off + 4 + sz) > len) {
                break;
            }
            if (tag == EXTID_EXTT || tag == EXTID_ZIP64) {
                skipped += (sz + 4);
            }
            off += (sz + 4);
        }
        return len - skipped;
    }

    /*
     * Writes extra data without EXTT and ZIP64.
     *
     * Extra timestamp and ZIP64 data is handled/output separately
     * in writeLOC and writeCEN.
     */
    private void writeExtra(byte[] extra) throws IOException {
        if (extra != null) {
            int len = extra.length;
            int off = 0;
            while (off + 4 <= len) {
                int tag = get16(extra, off);
                int sz = get16(extra, off + 2);
                if (sz < 0 || (off + 4 + sz) > len) {
                    writeBytes(extra, off, len - off);
                    return;
                }
                if (tag != EXTID_EXTT && tag != EXTID_ZIP64) {
                    writeBytes(extra, off, sz + 4);
                }
                off += (sz + 4);
            }
            if (off < len) {
                writeBytes(extra, off, len - off);
            }
        }
    }

    /*
     * Writes an array of bytes to the output stream.
     */
    private void writeBytes(byte[] b, int off, int len) throws IOException {
        super.out.write(b, off, len);
        written += len;
    }
}
