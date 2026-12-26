package top.wcpe.mc.plugin.serverprobe.e2e.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 验收使用的最小严格 JSON 解析器。
 *
 * <p>验收桩不能依赖具体服务端的 JSON 库（Java 8 与代理端都要能加载），
 * 而逐字段断言又必须真正解析响应而不是做字符串包含。因此这里只实现读取所需的子集：
 * 对象、数组、字符串（含转义）、整数/小数、布尔与 null；注释、单引号和尾随逗号一律拒绝。</p>
 */
public final class McpJson {

    /** 最大嵌套深度：MCP 响应是浅结构，超深只可能是坏数据。 */
    private static final int MAX_DEPTH = 16;

    private McpJson() {
    }

    /** 解析一份完整 JSON 文档。 */
    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON 文本为空");
        }
        Reader reader = new Reader(text);
        Object value = reader.readValue(0);
        reader.requireEnd();
        return value;
    }

    /** 把解析结果收窄为 JSON 对象。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Object value, String description) {
        if (!(value instanceof Map)) {
            throw new IllegalStateException(description + " 不是 JSON 对象");
        }
        return (Map<String, Object>) value;
    }

    /** 把解析结果收窄为 JSON 数组。 */
    @SuppressWarnings("unchecked")
    public static List<Object> array(Object value, String description) {
        if (!(value instanceof List)) {
            throw new IllegalStateException(description + " 不是 JSON 数组");
        }
        return (List<Object>) value;
    }

    /** 取对象中的字段；字段必须存在（值可以为 null）。 */
    public static Object field(Map<String, Object> object, String key, String description) {
        if (!object.containsKey(key)) {
            throw new IllegalStateException(description + " 缺少字段 " + key);
        }
        return object.get(key);
    }

    /** 要求字段存在且为字符串。 */
    public static String stringField(Map<String, Object> object, String key, String description) {
        Object value = field(object, key, description);
        if (!(value instanceof String)) {
            throw new IllegalStateException(description + " 字段 " + key + " 不是字符串");
        }
        return (String) value;
    }

    /** 要求字段存在且为数字。 */
    public static Number numberField(Map<String, Object> object, String key, String description) {
        Object value = field(object, key, description);
        if (!(value instanceof Number)) {
            throw new IllegalStateException(description + " 字段 " + key + " 不是数字");
        }
        return (Number) value;
    }

    /** 要求字段存在且为布尔值。 */
    public static boolean booleanField(Map<String, Object> object, String key, String description) {
        Object value = field(object, key, description);
        if (!(value instanceof Boolean)) {
            throw new IllegalStateException(description + " 字段 " + key + " 不是布尔值");
        }
        return (Boolean) value;
    }

    /** 要求字段存在且为数组。 */
    public static List<Object> arrayField(Map<String, Object> object, String key, String description) {
        return array(field(object, key, description), description + "." + key);
    }

    /** 要求字段存在且为对象。 */
    public static Map<String, Object> objectField(Map<String, Object> object, String key, String description) {
        return object(field(object, key, description), description + "." + key);
    }

    /** 递归下降读取器。 */
    private static final class Reader {

        private final String text;
        private int pos;

        private Reader(String text) {
            this.text = text;
        }

        private Object readValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON 嵌套过深");
            }
            skipWhitespace();
            if (pos >= text.length()) {
                throw new IllegalArgumentException("JSON 意外结束");
            }
            char ch = text.charAt(pos);
            switch (ch) {
                case '{':
                    return readObject(depth);
                case '[':
                    return readArray(depth);
                case '"':
                    return readString();
                case 't':
                    readLiteral("true");
                    return Boolean.TRUE;
                case 'f':
                    readLiteral("false");
                    return Boolean.FALSE;
                case 'n':
                    readLiteral("null");
                    return null;
                default:
                    if (ch == '-' || (ch >= '0' && ch <= '9')) {
                        return readNumber();
                    }
                    throw new IllegalArgumentException("非法 JSON 字符，位置 " + pos);
            }
        }

        private Map<String, Object> readObject(int depth) {
            expect('{');
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            skipWhitespace();
            if (peek() == '}') {
                pos++;
                return result;
            }
            while (true) {
                skipWhitespace();
                String key = readString();
                skipWhitespace();
                expect(':');
                result.put(key, readValue(depth + 1));
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    pos++;
                } else if (next == '}') {
                    pos++;
                    return result;
                } else {
                    throw new IllegalArgumentException("JSON 对象缺少逗号或右花括号，位置 " + pos);
                }
            }
        }

        private List<Object> readArray(int depth) {
            expect('[');
            List<Object> result = new ArrayList<Object>();
            skipWhitespace();
            if (peek() == ']') {
                pos++;
                return result;
            }
            while (true) {
                result.add(readValue(depth + 1));
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    pos++;
                } else if (next == ']') {
                    pos++;
                    return result;
                } else {
                    throw new IllegalArgumentException("JSON 数组缺少逗号或右方括号，位置 " + pos);
                }
            }
        }

        private String readString() {
            expect('"');
            StringBuilder value = new StringBuilder();
            while (pos < text.length()) {
                char ch = text.charAt(pos++);
                if (ch == '"') {
                    return value.toString();
                }
                if (ch != '\\') {
                    value.append(ch);
                    continue;
                }
                if (pos >= text.length()) {
                    throw new IllegalArgumentException("JSON 字符串转义不完整");
                }
                char escaped = text.charAt(pos++);
                switch (escaped) {
                    case '"':
                    case '\\':
                    case '/':
                        value.append(escaped);
                        break;
                    case 'b':
                        value.append('\b');
                        break;
                    case 'f':
                        value.append('\f');
                        break;
                    case 'n':
                        value.append('\n');
                        break;
                    case 'r':
                        value.append('\r');
                        break;
                    case 't':
                        value.append('\t');
                        break;
                    case 'u':
                        if (pos + 4 > text.length()) {
                            throw new IllegalArgumentException("JSON Unicode 转义不完整");
                        }
                        try {
                            value.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException exception) {
                            throw new IllegalArgumentException("JSON Unicode 转义无效，位置 " + pos);
                        }
                        pos += 4;
                        break;
                    default:
                        throw new IllegalArgumentException("非法 JSON 转义，位置 " + pos);
                }
            }
            throw new IllegalArgumentException("JSON 字符串未闭合");
        }

        private Object readNumber() {
            int start = pos;
            if (peek() == '-') {
                pos++;
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
            boolean decimal = false;
            if (pos < text.length() && text.charAt(pos) == '.') {
                decimal = true;
                pos++;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                decimal = true;
                pos++;
                if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            String raw = text.substring(start, pos);
            if (raw.isEmpty() || "-".equals(raw)) {
                throw new IllegalArgumentException("非法 JSON 数字，位置 " + start);
            }
            try {
                if (decimal) {
                    return Double.valueOf(raw);
                }
                return Long.valueOf(raw);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("非法 JSON 数字，位置 " + start);
            }
        }

        private void readLiteral(String literal) {
            if (!text.startsWith(literal, pos)) {
                throw new IllegalArgumentException("非法 JSON 字面量，位置 " + pos);
            }
            pos += literal.length();
        }

        private void skipWhitespace() {
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
                    pos++;
                } else {
                    return;
                }
            }
        }

        private char peek() {
            if (pos >= text.length()) {
                throw new IllegalArgumentException("JSON 意外结束");
            }
            return text.charAt(pos);
        }

        private void expect(char expected) {
            if (pos >= text.length() || text.charAt(pos) != expected) {
                throw new IllegalArgumentException("期望 '" + expected + "'，位置 " + pos);
            }
            pos++;
        }

        private void requireEnd() {
            skipWhitespace();
            if (pos != text.length()) {
                throw new IllegalArgumentException("JSON 文档后存在多余内容，位置 " + pos);
            }
        }
    }
}
