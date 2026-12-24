package dev.apksim.wear;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * The few parts of the protobuf wire format Health Services' messages use. Its client sends and reads them as bytes, so
 * writing them here needs none of the app's (possibly minified) message classes.
 */
final class Proto {
  private Proto() {}

  static final class Writer {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    Writer varint(int field, long value) {
      raw((long) field << 3);
      raw(value);
      return this;
    }

    Writer fixed64(int field, double value) {
      raw((long) field << 3 | 1);
      long bits = Double.doubleToRawLongBits(value);
      for (int i = 0; i < 8; i++) out.write((int) (bits >>> (i * 8)));
      return this;
    }

    Writer bytes(int field, byte[] value) {
      raw((long) field << 3 | 2);
      raw(value.length);
      out.write(value, 0, value.length);
      return this;
    }

    Writer string(int field, String value) {
      return bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    /** A nested message. */
    Writer message(int field, Consumer<Writer> body) {
      Writer w = new Writer();
      body.accept(w);
      return bytes(field, w.toBytes());
    }

    private void raw(long v) {
      while ((v & ~0x7FL) != 0) {
        out.write((int) (v & 0x7F | 0x80));
        v >>>= 7;
      }
      out.write((int) v);
    }

    byte[] toBytes() {
      return out.toByteArray();
    }
  }

  /**
   * Walks a message's fields: while {@link #next()}, {@link #field} is the number and {@link #number} or {@link #bytes}
   * the value. A malformed message throws IllegalArgumentException, which the caller's client gets from its Binder call.
   */
  static final class Reader {
    private final byte[] in;
    private int at;
    int field;
    /** A varint's value, or a fixed64's or fixed32's bits. */
    long number;
    /** A length-delimited field's value, else null. */
    byte[] bytes;

    Reader(byte[] in) {
      this.in = in == null ? new byte[0] : in;
    }

    boolean next() {
      if (at >= in.length) return false;
      long tag = raw();
      field = (int) (tag >>> 3);
      bytes = null;
      number = 0;
      switch ((int) (tag & 7)) {
        case 0 -> number = raw();
        case 1 -> number = fixed(8);
        case 5 -> number = fixed(4);
        case 2 -> {
          long n = raw();
          if (n < 0 || n > in.length - at) throw new IllegalArgumentException("truncated message");
          bytes = java.util.Arrays.copyOfRange(in, at, at + (int) n);
          at += (int) n;
        }
        default -> throw new IllegalArgumentException("wire type " + (tag & 7));
      }
      return true;
    }

    String string() {
      return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    /** A repeated number's values, when they came as one field. */
    long[] packed() {
      Reader r = new Reader(bytes);
      long[] out = new long[r.in.length];
      int n = 0;
      while (r.at < r.in.length) out[n++] = r.raw();
      return java.util.Arrays.copyOf(out, n);
    }

    private long fixed(int n) {
      if (n > in.length - at) throw new IllegalArgumentException("truncated message");
      long v = 0;
      for (int i = 0; i < n; i++) v |= (in[at++] & 0xFFL) << (i * 8);
      return v;
    }

    private long raw() {
      long v = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (at >= in.length) throw new IllegalArgumentException("truncated message");
        byte b = in[at++];
        v |= (b & 0x7FL) << shift;
        if (b >= 0) return v;
      }
      throw new IllegalArgumentException("varint too long");
    }
  }
}
