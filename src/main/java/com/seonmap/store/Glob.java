package com.seonmap.store;

/** Redis 방식의 패턴(*, ?, [abc], [^a], [a-z], 역슬래시) 비교. */
public final class Glob {

    private Glob() {
    }

    public static boolean matches(Bytes pattern, Bytes text) {
        byte[] p = pattern.array();
        byte[] t = text.array();
        int pi = 0;
        int ti = 0;
        int starPattern = -1;
        int starText = -1;
        while (ti < t.length) {
            if (pi < p.length && p[pi] == '*') {
                starPattern = ++pi;
                starText = ti;
                continue;
            }
            int next = pi < p.length ? matchOne(p, pi, t[ti]) : -1;
            if (next >= 0) {
                pi = next;
                ti++;
            } else if (starPattern >= 0) {
                pi = starPattern;
                ti = ++starText;
            } else {
                return false;
            }
        }
        while (pi < p.length && p[pi] == '*') {
            pi++;
        }
        return pi == p.length;
    }

    /** 한 글자가 맞으면 다음 패턴 위치, 아니면 -1. */
    private static int matchOne(byte[] p, int pi, byte c) {
        switch (p[pi]) {
            case '?':
                return pi + 1;
            case '\\':
                int literal = pi + 1 < p.length ? pi + 1 : pi;
                return p[literal] == c ? literal + 1 : -1;
            case '[':
                return matchClass(p, pi + 1, c & 0xff);
            default:
                return p[pi] == c ? pi + 1 : -1;
        }
    }

    private static int matchClass(byte[] p, int i, int c) {
        boolean negate = i < p.length && p[i] == '^';
        if (negate) {
            i++;
        }
        boolean found = false;
        while (i < p.length && p[i] != ']') {
            if (p[i] == '\\' && i + 1 < p.length) {
                i++;
                found |= (p[i] & 0xff) == c;
            } else if (i + 2 < p.length && p[i + 1] == '-' && p[i + 2] != ']') {
                int a = p[i] & 0xff;
                int b = p[i + 2] & 0xff;
                found |= c >= Math.min(a, b) && c <= Math.max(a, b);
                i += 2;
            } else {
                found |= (p[i] & 0xff) == c;
            }
            i++;
        }
        return found != negate ? Math.min(i + 1, p.length) : -1;
    }
}
