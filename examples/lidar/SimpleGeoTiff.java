import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Minimal decoder for single-band, classic (non-Big) TIFF rasters as used for
 * DGM1 GeoTIFFs. Supports strips and tiles, compression none/LZW/Deflate,
 * predictor 1/2/3, and 16/32-bit integer or 32/64-bit float samples.
 * The data is returned top row first.
 */
public class SimpleGeoTiff {

    public int width;
    public int height;
    public double[] values;

    private ByteBuffer bb;

    public static SimpleGeoTiff read(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = is.read(buf)) > 0;) {
            bos.write(buf, 0, n);
        }
        SimpleGeoTiff t = new SimpleGeoTiff();
        t.decode(bos.toByteArray());
        return t;
    }

    private long[] tag(int ifd, int wanted) {
        int n = bb.getShort(ifd) & 0xffff;
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + 12 * i;
            if ((bb.getShort(e) & 0xffff) != wanted) {
                continue;
            }
            int type = bb.getShort(e + 2) & 0xffff;
            int count = bb.getInt(e + 4);
            int size = type == 3 ? 2 : type == 4 ? 4 : 1;
            int pos = size * count <= 4 ? e + 8 : bb.getInt(e + 8);
            long[] res = new long[count];
            for (int k = 0; k < count; k++) {
                res[k] = size == 2 ? bb.getShort(pos + 2 * k) & 0xffff
                        : size == 4 ? bb.getInt(pos + 4 * k) & 0xffffffffL : bb.get(pos + k) & 0xff;
            }
            return res;
        }
        return null;
    }

    private long one(int ifd, int wanted, long dflt) {
        long[] v = tag(ifd, wanted);
        return v == null ? dflt : v[0];
    }

    private void decode(byte[] b) throws IOException {
        bb = ByteBuffer.wrap(b);
        if (b.length < 8 || (b[0] != 'I' && b[0] != 'M')) {
            throw new IOException("not a TIFF file");
        }
        ByteOrder order = b[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        bb.order(order);
        if (bb.getShort(2) != 42) {
            throw new IOException("unsupported TIFF variant (BigTIFF?)");
        }
        int ifd = bb.getInt(4);
        width = (int) one(ifd, 256, 0);
        height = (int) one(ifd, 257, 0);
        int bps = (int) one(ifd, 258, 8);
        int compression = (int) one(ifd, 259, 1);
        int spp = (int) one(ifd, 277, 1);
        int predictor = (int) one(ifd, 317, 1);
        int sampleFormat = (int) one(ifd, 339, 1);
        if (spp != 1) {
            throw new IOException("only single-band TIFF supported");
        }
        int bytesPer = bps / 8;

        long[] offsets;
        long[] counts;
        int cw;
        int ch;
        long[] tileW = tag(ifd, 322);
        if (tileW != null) {
            cw = (int) tileW[0];
            ch = (int) one(ifd, 323, 0);
            offsets = tag(ifd, 324);
            counts = tag(ifd, 325);
        } else {
            cw = width;
            ch = (int) Math.min(one(ifd, 278, height), height);
            offsets = tag(ifd, 273);
            counts = tag(ifd, 279);
        }
        int across = (width + cw - 1) / cw;
        values = new double[width * height];

        for (int ci = 0; ci < offsets.length; ci++) {
            byte[] raw = new byte[(int) counts[ci]];
            System.arraycopy(b, (int) offsets[ci], raw, 0, raw.length);
            byte[] chunk = new byte[cw * ch * bytesPer];
            if (compression == 1) {
                System.arraycopy(raw, 0, chunk, 0, Math.min(raw.length, chunk.length));
            } else if (compression == 5) {
                lzw(raw, chunk);
            } else if (compression == 8 || compression == 32946) {
                inflate(raw, chunk);
            } else {
                throw new IOException("unsupported TIFF compression: " + compression);
            }
            ByteBuffer cb = ByteBuffer.wrap(chunk).order(order);
            if (predictor == 2) {
                horizontal(chunk, cb, cw, ch, bytesPer);
            } else if (predictor == 3) {
                floatingPoint(chunk, cw, ch, bytesPer, order);
            } else if (predictor != 1) {
                throw new IOException("unsupported TIFF predictor: " + predictor);
            }
            int x0 = (ci % across) * cw;
            int y0 = (ci / across) * ch;
            for (int y = 0; y < ch && y0 + y < height; y++) {
                for (int x = 0; x < cw && x0 + x < width; x++) {
                    int p = (y * cw + x) * bytesPer;
                    double v;
                    if (sampleFormat == 3 && bytesPer == 4) {
                        v = cb.getFloat(p);
                    } else if (sampleFormat == 3 && bytesPer == 8) {
                        v = cb.getDouble(p);
                    } else if (bytesPer == 4) {
                        v = cb.getInt(p);
                    } else if (bytesPer == 2) {
                        v = sampleFormat == 2 ? cb.getShort(p) : cb.getShort(p) & 0xffff;
                    } else {
                        throw new IOException("unsupported sample size: " + bps);
                    }
                    values[(y0 + y) * width + x0 + x] = v;
                }
            }
        }
    }

    private static void horizontal(byte[] chunk, ByteBuffer cb, int w, int h, int bytesPer) {
        for (int y = 0; y < h; y++) {
            for (int x = 1; x < w; x++) {
                int p = (y * w + x) * bytesPer;
                if (bytesPer == 4) {
                    cb.putInt(p, cb.getInt(p) + cb.getInt(p - 4));
                } else if (bytesPer == 2) {
                    cb.putShort(p, (short) (cb.getShort(p) + cb.getShort(p - 2)));
                } else {
                    chunk[p] += chunk[p - 1];
                }
            }
        }
    }

    private static void floatingPoint(byte[] chunk, int w, int h, int bytesPer, ByteOrder order) {
        int rowLen = w * bytesPer;
        byte[] row = new byte[rowLen];
        for (int y = 0; y < h; y++) {
            int base = y * rowLen;
            for (int i = 1; i < rowLen; i++) {
                chunk[base + i] += chunk[base + i - 1];
            }
            System.arraycopy(chunk, base, row, 0, rowLen);
            for (int x = 0; x < w; x++) {
                for (int k = 0; k < bytesPer; k++) {
                    // the planes are stored most significant byte first
                    int plane = order == ByteOrder.BIG_ENDIAN ? k : bytesPer - 1 - k;
                    chunk[base + x * bytesPer + k] = row[plane * w + x];
                }
            }
        }
    }

    private static void inflate(byte[] in, byte[] out) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(in);
        try {
            int pos = 0;
            while (pos < out.length && !inf.finished()) {
                int n = inf.inflate(out, pos, out.length - pos);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) {
                    break;
                }
                pos += n;
            }
        } catch (DataFormatException e) {
            throw new IOException(e);
        } finally {
            inf.end();
        }
    }

    // TIFF flavour of LZW: MSB-first codes, 9..12 bits, "early change"
    private static void lzw(byte[] in, byte[] out) throws IOException {
        int[] prefix = new int[4096];
        byte[] suffix = new byte[4096];
        int[] length = new int[4096];
        for (int i = 0; i < 256; i++) {
            suffix[i] = (byte) i;
            length[i] = 1;
        }
        int next = 258;
        int bits = 9;
        int old = -1;
        int outPos = 0;
        long acc = 0;
        int nacc = 0;
        int inPos = 0;
        while (outPos < out.length) {
            while (nacc < bits) {
                if (inPos >= in.length) {
                    return;
                }
                acc = (acc << 8) | (in[inPos++] & 0xff);
                nacc += 8;
            }
            int code = (int) ((acc >> (nacc - bits)) & ((1 << bits) - 1));
            nacc -= bits;
            if (code == 257) {
                return;
            }
            if (code == 256) {
                next = 258;
                bits = 9;
                old = -1;
                continue;
            }
            if (old == -1) {
                if (code >= 256) {
                    throw new IOException("corrupt LZW data");
                }
            } else {
                if (code > next) {
                    throw new IOException("corrupt LZW data");
                }
                int src = code < next ? code : old;
                if (next < 4096) {
                    prefix[next] = old;
                    suffix[next] = firstByte(src, prefix, suffix, length);
                    length[next] = length[old] + 1;
                    next++;
                }
            }
            int len = length[code];
            for (int c = code, i = len; i > 0; i--) {
                if (outPos + i - 1 < out.length) {
                    out[outPos + i - 1] = suffix[c];
                }
                c = prefix[c];
            }
            outPos += len;
            old = code;
            if (next >= 2047) {
                bits = 12;
            } else if (next >= 1023) {
                bits = 11;
            } else if (next >= 511) {
                bits = 10;
            }
        }
    }
    private static byte firstByte(int code, int[] prefix, byte[] suffix, int[] length) {
        while (length[code] > 1) {
            code = prefix[code];
        }
        return suffix[code];
    }
}
