package com.seonmap.store;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 키와 값에 쓰는 바이트열. 내용으로 비교한다. 배열을 복사하지 않으므로 넘긴 뒤에 바꾸면 안 된다. */
public final class Bytes implements Comparable<Bytes> {

    private final byte[] data;
    private int hash;

    public Bytes(byte[] data) {
        this.data = data;
    }

    public static Bytes of(String text) {
        return new Bytes(text.getBytes(StandardCharsets.UTF_8));
    }

    public byte[] array() {
        return data;
    }

    public int length() {
        return data.length;
    }

    @Override
    public int compareTo(Bytes other) {
        return Arrays.compareUnsigned(data, other.data);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Bytes other && Arrays.equals(data, other.data);
    }

    @Override
    public int hashCode() {
        if (hash == 0) {
            hash = Arrays.hashCode(data);
        }
        return hash;
    }

    @Override
    public String toString() {
        return new String(data, StandardCharsets.UTF_8);
    }
}
