package jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Lightweight self-check for {@link BsonSchemaConverter}.
 *
 * Run with: java jsonschema.BsonSchemaConverterTest
 * Exits with status 0 on success, 1 if any case fails.
 */
public final class BsonSchemaConverterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        // --- empty "required": [] is dropped (MongoDB rejects it) ----------
        expectNoKey("top-level empty required",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"required\":[]}",
                "/required");

        expectNoKey("nested empty required",
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\","
                        + "\"properties\":{\"x\":{\"type\":\"string\"}},\"required\":[]}}}",
                "/properties/inner/required");

        expectNoKey("empty required inside array items",
                "{\"type\":\"array\",\"items\":{\"type\":\"object\",\"required\":[]}}",
                "/items/required");

        expectNoKey("empty required as $ref sibling",
                "{\"$defs\":{\"t\":{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}}}},"
                        + "\"type\":\"object\",\"properties\":{\"p\":{\"$ref\":\"#/$defs/t\",\"required\":[]}}}",
                "/properties/p/required");

        // --- non-empty "required" is preserved verbatim --------------------
        expectEquals("non-empty required kept",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"required\":[\"a\"]}",
                "/required", "[\"a\"]");

        // --- nullable format fields: ["string","null"] is the absent-value convention
        expectEquals("nullable date-time -> [date,null]",
                field("{\"type\":[\"string\",\"null\"],\"format\":\"date-time\"}"),
                "/properties/f", "{\"bsonType\":[\"date\",\"null\"]}");
        expectEquals("nullable date keeps type, strict pattern",
                field("{\"type\":[\"string\",\"null\"],\"format\":\"date\"}"),
                "/properties/f", "{\"type\":[\"string\",\"null\"],\"pattern\":\"^\\\\d{4}-\\\\d{2}-\\\\d{2}$\"}");
        expectEquals("nullable decimal -> [decimal,null]",
                field("{\"type\":[\"string\",\"null\"],\"format\":\"decimal\"}"),
                "/properties/f", "{\"bsonType\":[\"decimal\",\"null\"]}");

        // --- integers: int (32 bit) by default, long with format int64 -----
        expectEquals("integer -> int",
                field("{\"type\":\"integer\"}"),
                "/properties/f", "{\"bsonType\":\"int\"}");
        expectEquals("integer int64 -> long",
                field("{\"type\":\"integer\",\"format\":\"int64\"}"),
                "/properties/f", "{\"bsonType\":\"long\"}");
        expectEquals("nullable integer int64 -> [long,null]",
                field("{\"type\":[\"integer\",\"null\"],\"format\":\"int64\"}"),
                "/properties/f", "{\"bsonType\":[\"long\",\"null\"]}");
        expectEquals("int64 keeps numeric constraints",
                field("{\"type\":\"integer\",\"format\":\"int64\",\"minimum\":0}"),
                "/properties/f", "{\"bsonType\":\"long\",\"minimum\":0}");
        expectEquals("int64 via $ref -> long",
                "{\"$defs\":{\"big\":{\"type\":\"integer\",\"format\":\"int64\"}},"
                        + "\"type\":\"object\",\"properties\":{\"f\":{\"$ref\":\"#/$defs/big\"}}}",
                "/properties/f", "{\"bsonType\":\"long\"}");
        expectThrows("int64 on type string rejected",
                field("{\"type\":\"string\",\"format\":\"int64\"}"));
        expectThrows("int64 on type number rejected",
                field("{\"type\":\"number\",\"format\":\"int64\"}"));
        expectThrows("int64 without type rejected",
                field("{\"format\":\"int64\"}"));

        // --- anyOf with a decimal branch; non-decimal ---------------------
        expectEquals("anyOf decimal + enum",
                field("{\"anyOf\":[{\"type\":\"string\",\"format\":\"decimal\"},{\"enum\":[\"FULL\"]}]}"),
                "/properties/f", "{\"anyOf\":[{\"bsonType\":\"decimal\"},{\"enum\":[\"FULL\"]}]}");
        expectEquals("anyOf decimal + non-decimal + null",
                field("{\"anyOf\":[{\"type\":\"string\",\"format\":\"decimal\"},"
                        + "{\"type\":\"string\",\"format\":\"non-decimal\"},{\"type\":\"null\"}]}"),
                "/properties/f", "{\"anyOf\":[{\"bsonType\":\"decimal\"},"
                        + "{\"type\":\"string\",\"minLength\":1,\"not\":{\"pattern\":\"" + DEC + "\"}},{\"type\":\"null\"}]}");
        expectEquals("non-decimal -> non-empty, non-numeric string",
                field("{\"type\":\"string\",\"format\":\"non-decimal\"}"),
                "/properties/f", "{\"type\":\"string\",\"minLength\":1,\"not\":{\"pattern\":\"" + DEC + "\"}}");
        expectEquals("nullable non-decimal keeps type array",
                field("{\"type\":[\"string\",\"null\"],\"format\":\"non-decimal\"}"),
                "/properties/f", "{\"type\":[\"string\",\"null\"],\"minLength\":1,\"not\":{\"pattern\":\"" + DEC + "\"}}");
        expectEquals("non-decimal keeps caller's minLength",
                field("{\"type\":\"string\",\"format\":\"non-decimal\",\"minLength\":3}"),
                "/properties/f", "{\"type\":\"string\",\"minLength\":3,\"not\":{\"pattern\":\"" + DEC + "\"}}");
        expectEquals("non-decimal with own not -> exclusion in allOf",
                field("{\"type\":\"string\",\"format\":\"non-decimal\",\"not\":{\"enum\":[\"X\"]}}"),
                "/properties/f", "{\"type\":\"string\",\"not\":{\"enum\":[\"X\"]},\"minLength\":1,"
                        + "\"allOf\":[{\"not\":{\"pattern\":\"" + DEC + "\"}}]}");
        expectPatternMatches("DECIMAL_PATTERN matches numbers",
                List.of("25", "25.00", "-0.5", "+3", ".5", "1.", "1.5E+3", "2e-7"), true);
        expectPatternMatches("DECIMAL_PATTERN rejects text",
                List.of("FULL", "1,250.00", "$25.00", "25.OO", " 25", "25 ", "1e", "-", ".", "e5", "0x1F"), false);
        expectThrows("non-decimal on type number rejected",
                field("{\"type\":\"number\",\"format\":\"non-decimal\"}"));
        expectThrows("empty branch + non-decimal rejected",
                field("{\"type\":\"string\",\"format\":\"non-decimal\",\"pattern\":\"^([A-Z]+|)$\"}"));

        // --- empty regex branch on a format field is an error -------------
        expectThrows("empty branch + date-time rejected",
                field("{\"type\":\"string\",\"format\":\"date-time\",\"pattern\":\"^(\\\\d{4}-\\\\d{2}-\\\\d{2}T\\\\d{2}:\\\\d{2}:\\\\d{2}Z|)$\"}"));
        expectThrows("empty branch + date rejected",
                field("{\"type\":\"string\",\"format\":\"date\",\"pattern\":\"^(\\\\d{4}-\\\\d{2}-\\\\d{2}|)$\"}"));
        expectThrows("optional-quantifier pattern + decimal rejected",
                field("{\"type\":\"string\",\"format\":\"decimal\",\"pattern\":\"^\\\\d*$\"}"));

        // --- unchanged behaviour around it --------------------------------
        expectEquals("strict pattern + date-time -> date, pattern dropped",
                field("{\"type\":\"string\",\"format\":\"date-time\",\"pattern\":\"^\\\\d{4}-\\\\d{2}-\\\\d{2}T.*Z$\"}"),
                "/properties/f", "{\"bsonType\":\"date\"}");
        expectEquals("empty branch on plain string passes through",
                field("{\"type\":\"string\",\"pattern\":\"^([A-Z0-9]{11}|)$\"}"),
                "/properties/f", "{\"type\":\"string\",\"pattern\":\"^([A-Z0-9]{11}|)$\"}");

        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static final String DEC = BsonSchemaConverter.DECIMAL_PATTERN.replace("\\", "\\\\");

    private static void expectPatternMatches(String label, List<String> values, boolean expected) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(BsonSchemaConverter.DECIMAL_PATTERN);
        List<String> wrong = values.stream().filter(v -> p.matcher(v).matches() != expected).toList();
        if (wrong.isEmpty()) {
            pass("%-40s %s", label, values);
        } else {
            fail("%-40s wrong for %s", label, wrong);
        }
    }

    /** Wraps a property subschema in an object schema under the name "f". */
    private static String field(String subschemaJson) {
        return "{\"type\":\"object\",\"properties\":{\"f\":" + subschemaJson + "}}";
    }

    private static void expectThrows(String label, String schemaJson) {
        try {
            BsonSchemaConverter.toBsonSchema(schemaJson);
            fail("%-40s expected IllegalArgumentException but conversion succeeded", label);
        } catch (IllegalArgumentException e) {
            pass("%-40s rejected: %s", label, e.getMessage());
        } catch (Exception e) {
            fail("%-40s expected IllegalArgumentException, got %s: %s", label, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    private static void expectNoKey(String label, String schemaJson, String pointer) throws Exception {
        JsonNode out = BsonSchemaConverter.toBsonSchema(schemaJson);
        if (out.at(pointer).isMissingNode()) {
            pass("%-40s %s absent", label, pointer);
        } else {
            fail("%-40s expected %s to be absent, got %s", label, pointer, out.at(pointer));
        }
    }

    private static void expectEquals(String label, String schemaJson, String pointer, String expectedJson)
            throws Exception {
        JsonNode out = BsonSchemaConverter.toBsonSchema(schemaJson);
        JsonNode expected = MAPPER.readTree(expectedJson);
        if (expected.equals(out.at(pointer))) {
            pass("%-40s %s == %s", label, pointer, expectedJson);
        } else {
            fail("%-40s expected %s at %s, got %s", label, expectedJson, pointer, out.at(pointer));
        }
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
