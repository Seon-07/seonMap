package com.seonmap.engine;

import com.seonmap.store.Bytes;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

public final class Numbers {

    private static final Pattern DECIMAL = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d{1,5})?");

    private Numbers() {
    }

    static long parseLong(Bytes value) {
        String text = value.toString();
        try {
            long parsed = Long.parseLong(text);
            // "+1", "01" 같은 표기는 Redis 처럼 거부한다
            if (Long.toString(parsed).equals(text)) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // 아래에서 같은 오류로 처리
        }
        throw CommandException.notInteger();
    }

    static double parseDouble(String text) {
        switch (text.toLowerCase(Locale.ROOT)) {
            case "inf", "+inf", "infinity", "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf", "-infinity":
                return Double.NEGATIVE_INFINITY;
            default:
                break;
        }
        if (!DECIMAL.matcher(text).matches()) {
            throw new CommandException("ERR value is not a valid float");
        }
        return Double.parseDouble(text);
    }

    static BigDecimal parseDecimal(Bytes value) {
        String text = value.toString();
        double approx = parseDouble(text);
        BigDecimal decimal = Double.isInfinite(approx) ? null : new BigDecimal(text);
        // 지수가 큰 값은 풀어 쓰면 메모리를 다 쓰므로 거부한다
        if (decimal == null || Math.abs((long) decimal.scale()) > 400) {
            throw new CommandException("ERR value is not a valid float");
        }
        return decimal;
    }

    static Bytes plain(BigDecimal value) {
        return Bytes.of(value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString());
    }

    public static String format(double value) {
        if (Double.isInfinite(value)) {
            return value > 0 ? "inf" : "-inf";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e17) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }
}
