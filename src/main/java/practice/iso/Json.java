package practice.iso;

import java.util.Collection;
import java.util.Map;

/** Writes maps, lists, strings, numbers and booleans as JSON. */
final class Json {

    private Json() {
    }

    static String of(Object value) {
        StringBuilder sb = new StringBuilder();
        write(value, sb);
        return sb.toString();
    }

    private static void write(Object v, StringBuilder sb) {
        if (v == null || v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> map) {
            String separator = "{";
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sb.append(separator);
                string(e.getKey().toString(), sb);
                sb.append(':');
                write(e.getValue(), sb);
                separator = ",";
            }
            sb.append(map.isEmpty() ? "{}" : "}");
        } else if (v instanceof Collection<?> list) {
            String separator = "[";
            for (Object o : list) {
                sb.append(separator);
                write(o, sb);
                separator = ",";
            }
            sb.append(list.isEmpty() ? "[]" : "]");
        } else {
            string(v.toString(), sb);
        }
    }

    private static void string(String s, StringBuilder sb) {
        sb.append('"');
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }
}
