package jsonschema;

import java.math.BigDecimal;
import java.time.Instant;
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

        // Fractional seconds beyond millisecond precision are silently dropped
        // (truncated, never rounded) -- java.util.Date / BSON dates only carry millis.
        expectDate("createdAt", "2026-04-27T12:00:00.123Z",          "2026-04-27T12:00:00.123Z");
        expectDate("createdAt", "2026-04-27T12:00:00.1234Z",         "2026-04-27T12:00:00.123Z");
        expectDate("createdAt", "2026-04-27T12:00:00.123456Z",       "2026-04-27T12:00:00.123Z");
        expectDate("createdAt", "2026-04-27T12:00:00.123456789Z",    "2026-04-27T12:00:00.123Z");
        // No rounding up, not even across a second/day/year boundary.
        expectDate("createdAt", "2026-04-27T12:00:00.1239Z",         "2026-04-27T12:00:00.123Z");
        expectDate("createdAt", "2026-04-27T12:00:00.999999999Z",    "2026-04-27T12:00:00.999Z");
        expectDate("createdAt", "2026-12-31T23:59:59.999999999Z",    "2026-12-31T23:59:59.999Z");
        // Same with a numeric offset.
        expectDate("createdAt", "2026-04-27T12:00:00.123456+02:00",  "2026-04-27T10:00:00.123Z");
        // Before the epoch, dropping digits must still mean "same digits, fewer of them"
        // (i.e. truncation of the written fraction, not rounding toward zero in epoch millis).
        expectDate("createdAt", "1969-12-31T23:59:59.999999Z",       "1969-12-31T23:59:59.999Z");
        expectDate("createdAt", "1960-01-01T00:00:00.0009Z",         "1960-01-01T00:00:00.000Z");
        // Beyond nanoseconds too: any number of extra digits is dropped (e.g. mainframe picoseconds).
        expectDate("createdAt", "2026-04-27T12:00:00.1234567890Z",       "2026-04-27T12:00:00.123Z");
        expectDate("createdAt", "2026-11-24T12:34:56.789123456789Z",     "2026-11-24T12:34:56.789Z");
        expectDate("createdAt", "2026-11-24T12:34:56.999999999999-04:00", "2026-11-24T16:34:56.999Z");
        expectDate("createdAt", "1969-12-31T23:59:59.999999999999Z",     "1969-12-31T23:59:59.999Z");
        // Still requires an offset.
        expectThrows("createdAt", "2026-04-27T12:00:00.123456789012",  "date-time", "picoseconds but no offset");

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

        // --- anyOf with a decimal branch --------------------------------
        String decimalOrFull = "{\"anyOf\":[{\"type\":\"string\",\"format\":\"decimal\"},"
                + "{\"enum\":[\"FULL\"]},{\"type\":\"null\"}]}";
        expectValue("anyOf", "decimal|enum: number",   decimalOrFull, "\"25.00\"", BigDecimal.class, new BigDecimal("25.00"));
        expectValue("anyOf", "decimal|enum: listed",   decimalOrFull, "\"FULL\"",  String.class, "FULL");
        expectValue("anyOf", "decimal|enum: null",     decimalOrFull, "null",      null, null);
        expectValueThrows("anyOf", "decimal|enum: unlisted", decimalOrFull, "\"N/A\"");
        expectValueThrows("anyOf", "decimal|enum: empty",    decimalOrFull, "\"\"");

        String decimalOrText = "{\"anyOf\":[{\"type\":\"string\",\"format\":\"decimal\"},"
                + "{\"type\":\"string\",\"format\":\"non-decimal\"}]}";
        expectValue("anyOf", "decimal|non-decimal: number", decimalOrText, "\"25.00\"", BigDecimal.class, new BigDecimal("25.00"));
        expectValue("anyOf", "decimal|non-decimal: text",   decimalOrText, "\"N/A\"",   String.class, "N/A");
        // The documented pitfall: a malformed number silently stays a string.
        expectValue("anyOf", "decimal|non-decimal: 1,250.00", decimalOrText, "\"1,250.00\"", String.class, "1,250.00");
        expectValueThrows("anyOf", "decimal|non-decimal: empty", decimalOrText, "\"\"");

        expectValue("anyOf", "branch via $ref",
                "{\"anyOf\":[{\"$ref\":\"#/$defs/money\"},{\"enum\":[\"FULL\"]}]}", "\"9.99\"",
                BigDecimal.class, new BigDecimal("9.99"));
        expectValue("anyOf", "inside array items",
                "{\"type\":\"array\",\"items\":" + decimalOrFull + "}", "[\"1.5\",\"FULL\"]",
                java.util.List.class, java.util.List.of(new BigDecimal("1.5"), "FULL"));
        expectValue("anyOf", "object branch still walked",
                "{\"anyOf\":[{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"format\":\"decimal\"}}},"
                        + "{\"type\":\"string\",\"format\":\"decimal\"}]}", "{\"a\":\"1.5\"}",
                Map.class, Map.of("a", new BigDecimal("1.5")));

        // --- non-decimal outside an anyOf: checked, never converted -----
        String nonDecimal = "{\"type\":\"string\",\"format\":\"non-decimal\"}";
        expectValue("non-decimal", "text stays string", nonDecimal, "\"N/A\"", String.class, "N/A");
        expectValueThrows("non-decimal", "number rejected", nonDecimal, "\"12\"");
        expectValueThrows("non-decimal", "exponent number rejected", nonDecimal, "\"1.5E+3\"");
        expectValue("non-decimal", "malformed number stays", nonDecimal, "\"$25.00\"", String.class, "$25.00");
        expectValueThrows("non-decimal", "empty rejected",  nonDecimal, "\"\"");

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
     * Expects a date-time conversion to succeed and produce exactly the instant
     * {@code expectedIso} (compared at millisecond precision).
     */
    private static void expectDate(String field, String value, String expectedIso) {
        long expectedMillis = Instant.parse(expectedIso).toEpochMilli();
        try {
            Map<String, Object> doc = JsonSchemaTypeConverter.convertJson(
                    document(field, value), schema(field, "date-time"));
            Object actual = doc.get(field);
            if (actual instanceof Date d && d.getTime() == expectedMillis) {
                pass("[date-time] %-36s == %s", value, expectedIso);
            } else {
                fail("[date-time] %-36s expected %s but got %s", value, expectedIso,
                        actual instanceof Date d ? d.toInstant().toString() : String.valueOf(actual));
            }
        } catch (Exception e) {
            fail("[date-time] %-36s expected %s but threw: %s", value, expectedIso, e.getMessage());
        }
    }

    /**
     * Converts {@code {"n": valueJson}} against a schema with {@code fieldSchema} at "n"
     * and expects the result to be of {@code expectedType} and equal to {@code expected}.
     */
    private static void expectNumber(String label, String fieldSchema, String valueJson,
                                     Class<?> expectedType, Object expected) {
        expectValue("int64", label, fieldSchema, valueJson, expectedType, expected);
    }

    private static void expectNumberThrows(String label, String fieldSchema, String valueJson) {
        expectValueThrows("int64", label, fieldSchema, valueJson);
    }

    private static void expectValue(String tag, String label, String fieldSchema, String valueJson,
                                    Class<?> expectedType, Object expected) {
        try {
            Map<String, Object> doc = JsonSchemaTypeConverter.convertJson(
                    "{\"n\":" + valueJson + "}", numberSchema(fieldSchema));
            Object actual = doc.get("n");
            boolean typeOk = expectedType == null ? actual == null : expectedType.isInstance(actual);
            if (typeOk && java.util.Objects.equals(expected, actual)) {
                pass("[%s] %-30s -> %s", tag, label, describe(actual));
            } else {
                fail("[%s] %-30s expected %s but got %s", tag, label, expected, describe(actual));
            }
        } catch (Exception e) {
            fail("[%s] %-30s threw: %s", tag, label, e.getMessage());
        }
    }

    private static void expectValueThrows(String tag, String label, String fieldSchema, String valueJson) {
        try {
            JsonSchemaTypeConverter.convertJson("{\"n\":" + valueJson + "}", numberSchema(fieldSchema));
            fail("[%s] %-30s expected to throw but succeeded", tag, label);
        } catch (IllegalArgumentException e) {
            pass("[%s] %-30s rejected: %s", tag, label, e.getMessage());
        } catch (Exception e) {
            fail("[%s] %-30s expected IllegalArgumentException, got %s: %s",
                    tag, label, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    /** Object schema with {@code fieldSchema} at "n" and a reusable "money" definition. */
    private static String numberSchema(String fieldSchema) {
        return "{\"$defs\":{\"money\":{\"type\":\"string\",\"format\":\"decimal\"}},"
                + "\"type\":\"object\",\"properties\":{\"n\":" + fieldSchema + "}}";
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
