package jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonNodePath;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion.VersionFlag;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.walk.JsonSchemaWalkListener;
import com.networknt.schema.walk.WalkEvent;
import com.networknt.schema.walk.WalkFlow;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Walks a JSON document against a JSON schema and replaces string values
 * with native Java instances when the schema specifies one of these
 * (type, format) pairs:
 *
 *   { "type": "string", "format": "date-time" } -> java.util.Date
 *   { "type": "string", "format": "decimal"   } -> java.math.BigDecimal
 *   { "type": "string", "format": "boolean"   } -> java.lang.Boolean
 *
 * and widens integral numbers to java.lang.Long where the schema says
 *
 *   { "type": "integer", "format": "int64" }
 *
 * so that they are stored as BSON long even when the value would fit into
 * 32 bits (a JSON/EJSON parser yields Integer for those, which the driver
 * would write as BSON int and the {"bsonType": "long"} validator rejects).
 *
 * { "type": "string", "format": "non-decimal" } is not converted, but a value
 * that is empty or parses as a decimal is rejected there.
 *
 * A string value checked against an anyOf is matched against the branches
 * together, not branch by branch (see {@link AnyOfListener}). For
 *
 *   { "anyOf": [ { "type": "string", "format": "decimal" },
 *                { "enum": [ "FULL" ] } ] }
 *
 * "25.00" becomes a BigDecimal and "FULL" stays a String. A value that no
 * branch accepts is rejected.
 *
 * Schema features such as $ref, properties, items, additionalProperties,
 * allOf/anyOf/oneOf are handled by delegating schema traversal to the
 * networknt json-schema-validator library: $ref nodes are resolved before
 * the listener sees them, so we always observe the effective subschema.
 *
 * The document and any nested Lists must be mutable: the conversion is
 * performed in place via Map.put and List.set. Map.of(...) / List.of(...)
 * and Arrays.asList(array) are not supported.
 */
public final class JsonSchemaTypeConverter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonSchemaTypeConverter() {
    }

    /** Mutates {@code document} in place. */
    public static void convert(Map<String, Object> document, JsonNode schema) {
        convert(document, schema, JsonSchemaFactory.getInstance(VersionFlag.V202012));
    }

    /** Same as {@link #convert(Map, JsonNode)} but with a caller-supplied factory
     *  (useful when the schema needs custom URI resolvers, meta-schema, etc.). */
    public static void convert(Map<String, Object> document, JsonNode schema, JsonSchemaFactory factory) {
        // Build a throwaway JsonNode shadow so networknt has something to walk.
        // The shadow is structurally parallel to `document`, so InstanceLocation
        // paths produced by the walker map directly onto Map keys / List indices.
        JsonNode shadow = MAPPER.valueToTree(document);

        List<Conversion> conversions = new ArrayList<>();
        SchemaValidatorsConfig config = new SchemaValidatorsConfig();
        // We listen on "type" because every subschema we care about declares one,
        // and the walker fires this listener with the resolved (post-$ref) schema node.
        config.addKeywordWalkListener("type", new ConversionListener(conversions));
        // String values under an anyOf are decided across all branches at once;
        // that listener skips the per-branch walk for them.
        config.addKeywordWalkListener("anyOf", new AnyOfListener(conversions, schema));

        JsonSchema jsonSchema = factory.getSchema(schema, config);
        jsonSchema.walk(shadow, false);

        for (Conversion c : conversions) {
            applyConversion(document, c.path, c.value);
        }
    }

    /** Convenience overload that parses both inputs from JSON strings. */
    public static Map<String, Object> convertJson(String documentJson, String schemaJson) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> document = MAPPER.readValue(documentJson, Map.class);
        JsonNode schema = MAPPER.readTree(schemaJson);
        convert(document, schema);
        return document;
    }

    private record Conversion(JsonNodePath path, Object value) {
    }

    private static final class ConversionListener implements JsonSchemaWalkListener {
        private final List<Conversion> conversions;

        ConversionListener(List<Conversion> conversions) {
            this.conversions = conversions;
        }

        @Override
        public WalkFlow onWalkStart(WalkEvent walkEvent) {
            JsonNode dataNode = walkEvent.getInstanceNode();
            if (dataNode == null || !(dataNode.isTextual() || dataNode.isIntegralNumber())) {
                return WalkFlow.CONTINUE;
            }

            JsonNode schemaNode = walkEvent.getSchema().getSchemaNode();
            if (schemaNode == null || !schemaNode.isObject()) {
                return WalkFlow.CONTINUE;
            }

            JsonNode typeNode = schemaNode.get("type");
            JsonNode formatNode = schemaNode.get("format");

            if (dataNode.isIntegralNumber()) {
                if (formatNode != null && "int64".equals(formatNode.asText())
                        && declaresType(typeNode, "integer")) {
                    widenToLong(dataNode, walkEvent);
                }
                return WalkFlow.CONTINUE;
            }

            if (!declaresType(typeNode, "string")) return WalkFlow.CONTINUE;
            if (formatNode == null || !formatNode.isTextual()) return WalkFlow.CONTINUE;

            String format = formatNode.asText();
            String value = dataNode.asText();
            Object converted;
            try {
                converted = convertFormat(format, value);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(
                        "cannot convert value \"" + value + "\" at "
                                + walkEvent.getInstanceLocation()
                                + " to format \"" + format + "\": " + e.getMessage() + emptyHint(value), e);
            }

            if (converted != null) {
                conversions.add(new Conversion(walkEvent.getInstanceLocation(), converted));
            }
            return WalkFlow.CONTINUE;
        }

        private void widenToLong(JsonNode dataNode, WalkEvent walkEvent) {
            if (dataNode.isLong()) return; // already a Long in the document
            if (!dataNode.canConvertToLong()) {
                throw new IllegalArgumentException(
                        "cannot convert value " + dataNode.asText() + " at "
                                + walkEvent.getInstanceLocation()
                                + " to format \"int64\": out of 64-bit range");
            }
            conversions.add(new Conversion(walkEvent.getInstanceLocation(), dataNode.longValue()));
        }

        @Override
        public void onWalkEnd(WalkEvent walkEvent, Set<ValidationMessage> validationMessages) {
        }
    }

    /**
     * Decides a string value against all branches of an anyOf at once. The
     * per-branch "type" listener cannot do that: it would reject "FULL" in the
     * decimal branch without knowing that an enum branch accepts it.
     *
     * Branches that convert (string + date-time / decimal / boolean) are tried
     * first, in order; the first that parses wins. Otherwise the value stays a
     * String if some branch accepts it as one: an enum that lists it, a
     * non-decimal branch (non-empty, does not parse as a decimal), or any other
     * branch that admits strings. If no branch accepts it, the value is rejected.
     * Non-string values (objects, arrays, numbers) are left to the normal walk.
     */
    private static final class AnyOfListener implements JsonSchemaWalkListener {
        private static final int MAX_REF_HOPS = 32;

        private final List<Conversion> conversions;
        private final JsonNode root;

        AnyOfListener(List<Conversion> conversions, JsonNode root) {
            this.conversions = conversions;
            this.root = root;
        }

        @Override
        public WalkFlow onWalkStart(WalkEvent walkEvent) {
            JsonNode dataNode = walkEvent.getInstanceNode();
            if (dataNode == null || !dataNode.isTextual()) return WalkFlow.CONTINUE;
            JsonNode schemaNode = walkEvent.getSchema().getSchemaNode();
            JsonNode anyOf = schemaNode == null ? null : schemaNode.get("anyOf");
            if (anyOf == null || !anyOf.isArray()) return WalkFlow.CONTINUE;

            String value = dataNode.asText();
            List<String> reasons = new ArrayList<>();
            List<JsonNode> branches = new ArrayList<>();
            for (JsonNode raw : anyOf) branches.add(resolve(raw));

            for (JsonNode branch : branches) {
                String format = convertingFormat(branch);
                if (format == null) continue;
                try {
                    conversions.add(new Conversion(walkEvent.getInstanceLocation(), convertFormat(format, value)));
                    return WalkFlow.SKIP;
                } catch (RuntimeException e) {
                    reasons.add("format \"" + format + "\": " + e.getMessage());
                }
            }
            for (JsonNode branch : branches) {
                if (acceptsAsString(branch, value, reasons)) return WalkFlow.SKIP;
            }
            throw new IllegalArgumentException(
                    "value \"" + value + "\" at " + walkEvent.getInstanceLocation()
                            + " matches no branch of anyOf (" + String.join("; ", reasons) + ")"
                            + emptyHint(value));
        }

        @Override
        public void onWalkEnd(WalkEvent walkEvent, Set<ValidationMessage> validationMessages) {
        }

        /** Follows internal "#/..." $refs; anything unresolvable is returned as is. */
        private JsonNode resolve(JsonNode node) {
            for (int i = 0; i < MAX_REF_HOPS && node != null && node.isObject(); i++) {
                JsonNode ref = node.get("$ref");
                if (ref == null || !ref.isTextual() || !ref.asText().startsWith("#")) return node;
                JsonNode target = ref.asText().equals("#") ? root : root.at(ref.asText().substring(1));
                if (target.isMissingNode()) return node;
                node = target;
            }
            return node;
        }

        /** The format if {@code branch} converts strings to another Java type, else null. */
        private static String convertingFormat(JsonNode branch) {
            if (branch == null || !branch.isObject() || !declaresType(branch.get("type"), "string")) return null;
            JsonNode format = branch.get("format");
            if (format == null || !format.isTextual()) return null;
            return CONVERTING_FORMATS.contains(format.asText()) ? format.asText() : null;
        }

        private static boolean acceptsAsString(JsonNode branch, String value, List<String> reasons) {
            if (branch == null) return false;
            if (branch.isBoolean()) return branch.asBoolean();
            if (!branch.isObject()) return false;
            JsonNode enumNode = branch.get("enum");
            if (enumNode != null && enumNode.isArray()) {
                for (JsonNode e : enumNode) {
                    if (e.isTextual() && e.asText().equals(value)) return true;
                }
                reasons.add("not one of enum " + enumNode);
                return false;
            }
            JsonNode typeNode = branch.get("type");
            if (typeNode != null && !declaresType(typeNode, "string")) return false;
            JsonNode format = branch.get("format");
            if (format != null && format.isTextual()) {
                if (CONVERTING_FORMATS.contains(format.asText())) return false; // tried above
                if ("non-decimal".equals(format.asText())) {
                    try {
                        checkNonDecimal(value);
                    } catch (IllegalArgumentException e) {
                        reasons.add("format \"non-decimal\": " + e.getMessage());
                        return false;
                    }
                }
            }
            return true; // plain string, other formats, untyped: MongoDB validates the rest
        }
    }

    /** Formats whose string values are replaced by another Java type. */
    private static final Set<String> CONVERTING_FORMATS = Set.of("date-time", "decimal", "boolean");

    /**
     * Converts {@code value} for a string {@code format}. Returns null when the
     * format needs no conversion; throws when the value does not fit the format.
     */
    private static Object convertFormat(String format, String value) {
        return switch (format) {
            case "date-time"   -> parseDateTime(value);
            case "decimal"     -> parseDecimal(value);
            case "boolean"     -> parseBoolean(value);
            case "non-decimal" -> {
                checkNonDecimal(value);
                yield null;
            }
            default            -> null;
        };
    }

    private static final java.util.regex.Pattern DECIMAL_PATTERN =
            java.util.regex.Pattern.compile(BsonSchemaConverter.DECIMAL_PATTERN);

    /**
     * A non-decimal value must be non-empty and must not look like a number.
     * Uses the same regex that the BSON schema puts on non-decimal fields, so
     * the converter and the MongoDB validator agree.
     */
    private static void checkNonDecimal(String value) {
        if (value.isEmpty()) throw new IllegalArgumentException("empty string");
        if (DECIMAL_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("value is a number; it must be converted to a decimal");
        }
    }

    private static String emptyHint(String value) {
        return value.isEmpty()
                ? " (empty strings are not supported for format fields; send null for an absent"
                  + " value and declare \"type\": [\"string\", \"null\"] in the schema)"
                : "";
    }

    private static boolean declaresType(JsonNode typeNode, String name) {
        if (typeNode == null) return false;
        if (typeNode.isTextual()) return name.equals(typeNode.asText());
        if (typeNode.isArray()) {
            for (JsonNode t : typeNode) {
                if (t.isTextual() && name.equals(t.asText())) return true;
            }
        }
        return false;
    }

    private static BigDecimal parseDecimal(String value) {
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            // BigDecimal's own messages are often null or opaque ("Character t is neither ...").
            throw new IllegalArgumentException("not a decimal number", e);
        }
    }

    private static Boolean parseBoolean(String value) {
        if ("true".equalsIgnoreCase(value))  return Boolean.TRUE;
        if ("false".equalsIgnoreCase(value)) return Boolean.FALSE;
        throw new IllegalArgumentException("not a boolean: " + value);
    }

    private static Date parseDateTime(String value) {
        // RFC 3339 date-time: must carry a "Z" suffix or an explicit numeric offset.
        // OffsetDateTime.parse() uses ISO_OFFSET_DATE_TIME, which requires that.
        // Date.from() then keeps whole milliseconds and drops the rest (floor,
        // which for pre-epoch instants still means "same digits, fewer of them").
        return Date.from(OffsetDateTime.parse(dropExcessFraction(value)).toInstant());
    }

    /**
     * Per the guidelines, fractional digits beyond the third are silently
     * dropped, however many there are. OffsetDateTime accepts at most nine
     * (nanoseconds), so a mainframe timestamp with picoseconds would be
     * rejected; cut such a fraction down to nine digits first. Strings with
     * nine or fewer fractional digits are returned unchanged.
     */
    private static String dropExcessFraction(String value) {
        int t = Math.max(value.indexOf('T'), value.indexOf('t'));
        if (t < 0) return value;
        int dot = value.indexOf('.', t);
        if (dot < 0) return value;
        int end = dot + 1;
        while (end < value.length() && value.charAt(end) >= '0' && value.charAt(end) <= '9') end++;
        if (end - dot - 1 <= 9) return value;
        return value.substring(0, dot + 10) + value.substring(end);
    }

    @SuppressWarnings("unchecked")
    private static void applyConversion(Map<String, Object> root, JsonNodePath path, Object value) {
        int count = path.getNameCount();
        if (count == 0) return;

        Object current = root;
        for (int i = 0; i < count - 1; i++) {
            Object element = path.getElement(i);
            if (current instanceof Map<?, ?> map && element instanceof String name) {
                current = map.get(name);
            } else if (current instanceof List<?> list && element instanceof Integer idx) {
                current = list.get(idx);
            } else {
                return;
            }
            if (current == null) return;
        }

        Object last = path.getElement(count - 1);
        if (current instanceof Map<?, ?> map && last instanceof String name) {
            ((Map<String, Object>) map).put(name, value);
        } else if (current instanceof List<?> list && last instanceof Integer idx) {
            ((List<Object>) list).set(idx, value);
        }
    }
}
