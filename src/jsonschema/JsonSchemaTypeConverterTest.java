package jsonschema;

import java.math.BigDecimal;
import java.util.Date;
import java.util.Map;

/**
 * Lightweight self-check for {@link JsonSchemaTypeConverter}.
 *
 * Verifies that valid string values get converted to the expected Java
 * type, and that malformed values for our three special formats now
 * surface as an {@link IllegalArgumentException} (previously they were
 * silently left as strings — see the no-offset date-time case below).
 *
 * Run with: java jsonschema.JsonSchemaTypeConverterTest
 * Exits with status 0 on success, 1 if any case fails.
 */
public final class JsonSchemaTypeConverterTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        // --- date-time --------------------------------------------------
        expectConverts("createdAt", "2026-04-27T12:00:00Z",      "date-time", Date.class);
        expectConverts("createdAt", "2026-04-27T12:00:00+02:00", "date-time", Date.class);

        // The case that motivated this change: no zone offset, no "Z" suffix.
        // Previously silently left as a String; now must throw.
        expectThrows("createdAt", "2026-04-27T12:00:00",   "date-time", "missing offset");
        expectThrows("createdAt", "2026-04-27T12:00:00.0", "date-time", "missing offset");
        expectThrows("createdAt", "not-a-date",            "date-time", "garbage");

        // --- decimal ----------------------------------------------------
        expectConverts("amount", "12345.6789", "decimal", BigDecimal.class);
        expectConverts("amount", "0",          "decimal", BigDecimal.class);
        expectThrows  ("amount", "twelve",     "decimal", "non-numeric");

        // --- boolean ----------------------------------------------------
        expectConverts("active", "true",  "boolean", Boolean.class);
        expectConverts("active", "False", "boolean", Boolean.class);
        expectThrows  ("active", "yes",   "boolean", "not a boolean literal");

        // --- int64 ------------------------------------------------------
        // Integral numbers are widened to Long, also when they would fit into 32 bits.
        String int64 = "{\"type\":\"integer\",\"format\":\"int64\"}";
        expectNumber("int64 small value",        int64, "5",          Long.class, 5L);
        expectNumber("int64 beyond 32 bit",      int64, "3000000000", Long.class, 3000000000L);
        expectNumber("int64 negative",           int64, "-42",        Long.class, -42L);
        expectNumber("int64 nullable",           "{\"type\":[\"integer\",\"null\"],\"format\":\"int64\"}",
                "7", Long.class, 7L);
        expectNumber("int64 null stays null",    "{\"type\":[\"integer\",\"null\"],\"format\":\"int64\"}",
                "null", null, null);
        expectNumber("plain integer untouched",  "{\"type\":\"integer\"}", "5", Integer.class, 5);
        expectNumber("int64 inside array items",
                "{\"type\":\"array\",\"items\":" + int64 + "}", "[1,2]", java.util.List.class,
                java.util.List.of(1L, 2L));
        expectNumberThrows("int64 out of range",  int64, "99999999999999999999");

        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    /** Expects conversion to succeed and produce an instance of {@code expectedType}. */
    private static void expectConverts(String field, String value, String format, Class<?> expectedType) {
        String schemaJson = schema(field, format);
        String docJson    = document(field, value);
        try {
            Map<String, Object> doc = JsonSchemaTypeConverter.convertJson(docJson, schemaJson);
            Object actual = doc.get(field);
            if (actual != null && expectedType.isInstance(actual)) {
                pass("[%s] %-30s -> %s(%s)", format, value, expectedType.getSimpleName(), actual);
            } else {
                fail("[%s] %-30s expected %s but got %s",
                        format, value, expectedType.getSimpleName(),
                        actual == null ? "null" : actual.getClass().getName() + "(" + actual + ")");
            }
        } catch (Exception e) {
            fail("[%s] %-30s expected conversion to %s but threw: %s",
                    format, value, expectedType.getSimpleName(), e.getMessage());
        }
    }

    /**
     * Converts {@code {"n": valueJson}} against a schema with {@code fieldSchema} at "n"
     * and expects the result to be of {@code expectedType} and equal to {@code expected}.
     */
    private static void expectNumber(String label, String fieldSchema, String valueJson,
                                     Class<?> expectedType, Object expected) {
        try {
            Map<String, Object> doc = JsonSchemaTypeConverter.convertJson(
                    "{\"n\":" + valueJson + "}", numberSchema(fieldSchema));
            Object actual = doc.get("n");
            boolean typeOk = expectedType == null ? actual == null : expectedType.isInstance(actual);
            if (typeOk && java.util.Objects.equals(expected, actual)) {
                pass("[int64] %-30s -> %s", label, describe(actual));
            } else {
                fail("[int64] %-30s expected %s but got %s", label, expected, describe(actual));
            }
        } catch (Exception e) {
            fail("[int64] %-30s threw: %s", label, e.getMessage());
        }
    }

    private static void expectNumberThrows(String label, String fieldSchema, String valueJson) {
        try {
            JsonSchemaTypeConverter.convertJson("{\"n\":" + valueJson + "}", numberSchema(fieldSchema));
            fail("[int64] %-30s expected to throw but succeeded", label);
        } catch (IllegalArgumentException e) {
            pass("[int64] %-30s rejected: %s", label, e.getMessage());
        } catch (Exception e) {
            fail("[int64] %-30s expected IllegalArgumentException, got %s: %s",
                    label, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    private static String numberSchema(String fieldSchema) {
        return "{\"type\":\"object\",\"properties\":{\"n\":" + fieldSchema + "}}";
    }

    private static String describe(Object o) {
        if (o == null) return "null";
        if (o instanceof java.util.List<?> l) {
            return l.stream().map(JsonSchemaTypeConverterTest::describe).toList().toString();
        }
        return o.getClass().getSimpleName() + "(" + o + ")";
    }

    /** Expects conversion to throw {@link IllegalArgumentException}. */
    private static void expectThrows(String field, String value, String format, String reasonHint) {
        String schemaJson = schema(field, format);
        String docJson    = document(field, value);
        try {
            JsonSchemaTypeConverter.convertJson(docJson, schemaJson);
            fail("[%s] %-30s expected to throw (%s) but succeeded", format, value, reasonHint);
        } catch (IllegalArgumentException e) {
            pass("[%s] %-30s rejected (%s)", format, value, reasonHint);
        } catch (Exception e) {
            fail("[%s] %-30s expected IllegalArgumentException, got %s: %s",
                    format, value, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    private static String schema(String field, String format) {
        return "{\"type\":\"object\",\"properties\":{\"" + field
                + "\":{\"type\":\"string\",\"format\":\"" + format + "\"}}}";
    }

    private static String document(String field, String value) {
        return "{\"" + field + "\":\"" + value + "\"}";
    }

    private static void pass(String fmt, Object... args) {
        System.out.println("PASS  " + String.format(fmt, args));
        passed++;
    }

    private static void fail(String fmt, Object... args) {
        System.out.println("FAIL  " + String.format(fmt, args));
        failed++;
    }
}
