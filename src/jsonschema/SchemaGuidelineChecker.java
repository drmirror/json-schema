package jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Schema-level checks against the CVS data-modelling guidelines. These run on
 * the standard JSON schema, before any BSON translation, and do not alter it.
 *
 * Rule 1: a field declaration must not carry both "format" and "pattern".
 *         The format already implies the textual shape (and, for date-time /
 *         decimal / boolean, the value stops being a string in BSON), so a
 *         pattern next to it is at best redundant and at worst contradictory.
 * Rule 2: a field must not declare more than one non-null type in a "type"
 *         array, e.g. ["string", "number"]; values of several types must be
 *         specified as clauses of an anyOf.
 * Rule 3: "const" must not be used; MongoDB does not support it. Use a
 *         one-element "enum" instead.
 * Rule 4: an "enum" that is a branch of an anyOf must list only non-empty
 *         strings (null belongs in a separate {"type": "null"} branch).
 * Rule 5: in an anyOf that has a {"format": "decimal"} branch, every other
 *         string branch must either list its values in an "enum" or use
 *         {"format": "non-decimal"}; a bare {"type": "string"} branch would
 *         compete with the decimal branch for the same values.
 * Rule 6: {"format": "non-decimal"} may only appear as a branch of an anyOf
 *         that also has a decimal branch (or as a $defs / definitions entry
 *         that such a branch references).
 *
 * For rules 4 and 5, anyOf branches that are internal $refs ("#/...") are
 * resolved to classify them; the violation is reported at the branch.
 *
 * The walker visits every subschema position: properties, patternProperties,
 * additionalProperties, items / prefixItems, contains, allOf / anyOf / oneOf,
 * not, if / then / else, dependentSchemas, propertyNames, $defs and
 * definitions. Keyword values that hold data rather than schemas (enum,
 * const, default, examples) are not descended into. $ref targets are reported
 * where they are declared, not where they are referenced.
 */
public final class SchemaGuidelineChecker {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Keywords whose value is a single subschema (or a boolean schema). */
    private static final Set<String> SINGLE_SUBSCHEMA = Set.of(
            "items", "additionalItems", "additionalProperties",
            "unevaluatedItems", "unevaluatedProperties",
            "contains", "not", "if", "then", "else",
            "propertyNames", "contentSchema"
    );

    /** Keywords whose value is an array of subschemas (plus tuple-form items). */
    private static final Set<String> SUBSCHEMA_ARRAY = Set.of(
            "allOf", "anyOf", "oneOf", "prefixItems"
    );

    /** Keywords whose value is a name -> subschema map. */
    private static final Set<String> SUBSCHEMA_MAP = Set.of(
            "properties", "patternProperties", "dependentSchemas",
            "$defs", "definitions"
    );

    public static final String RULE_1_MESSAGE =
            "both \"format\" and \"pattern\" are set; use one or the other (guideline rule 1)";

    public static final String RULE_2_MESSAGE =
            "more than one non-null type in \"type\"; specify each type as a clause of an anyOf (guideline rule 2)";
    public static final String RULE_3_MESSAGE =
            "\"const\" is not supported by MongoDB; use a one-element \"enum\" instead (guideline rule 3)";
    public static final String RULE_4_MESSAGE =
            "an \"enum\" branch of an anyOf must list only non-empty strings (guideline rule 4)";
    public static final String RULE_5_MESSAGE =
            "string branch next to a decimal branch must list its values in an \"enum\" or use"
                    + " \"format\": \"non-decimal\" (guideline rule 5)";
    public static final String RULE_6_MESSAGE =
            "\"format\": \"non-decimal\" is only allowed as a branch of an anyOf that also has a"
                    + " \"format\": \"decimal\" branch (guideline rule 6)";

    /** One offending field: its JSON pointer within the schema and the rule message. */
    public record Violation(String pointer, String message) {
        @Override
        public String toString() {
            return (pointer.isEmpty() ? "#" : "#" + pointer) + ": " + message;
        }
    }

    private SchemaGuidelineChecker() {
    }

    /** Returns every violation found in {@code schema}, in document order; empty if the schema is clean. */
    public static List<Violation> check(JsonNode schema) {
        List<Violation> out = new ArrayList<>();
        new Walker(schema, out).walk(schema, "", false);
        return out;
    }

    /** Convenience overload that parses the schema from a JSON string. */
    public static List<Violation> check(String schemaJson) throws Exception {
        return check(MAPPER.readTree(schemaJson));
    }

    private static final class Walker {
        private static final int MAX_REF_HOPS = 32;

        private final JsonNode root;
        private final List<Violation> out;

        Walker(JsonNode root, List<Violation> out) {
            this.root = root;
            this.out = out;
        }

        /** {@code nonDecimalAllowed}: this position may carry format non-decimal (rule 6). */
        void walk(JsonNode node, String pointer, boolean nonDecimalAllowed) {
            if (node == null || !node.isObject()) return; // boolean schemas, nulls

            if (node.has("format") && node.has("pattern")) {
                out.add(new Violation(pointer, RULE_1_MESSAGE));
            }
            if (nonNullTypeCount(node.get("type")) > 1) {
                out.add(new Violation(pointer, RULE_2_MESSAGE));
            }
            if (node.has("const")) {
                out.add(new Violation(pointer, RULE_3_MESSAGE));
            }
            if (hasFormat(node, "non-decimal") && !nonDecimalAllowed) {
                out.add(new Violation(pointer, RULE_6_MESSAGE));
            }

            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String keyword = e.getKey();
                JsonNode value = e.getValue();
                String childPointer = pointer + "/" + escape(keyword);

                if (SUBSCHEMA_MAP.contains(keyword) && value.isObject()) {
                    boolean isDefs = keyword.equals("$defs") || keyword.equals("definitions");
                    for (Map.Entry<String, JsonNode> m : value.properties()) {
                        walk(m.getValue(), childPointer + "/" + escape(m.getKey()), isDefs);
                    }
                } else if (keyword.equals("anyOf") && value.isArray()) {
                    boolean hasDecimal = checkAnyOf(value, childPointer);
                    walkArray(value, childPointer, hasDecimal);
                } else if (SUBSCHEMA_ARRAY.contains(keyword) && value.isArray()) {
                    walkArray(value, childPointer, false);
                } else if (SINGLE_SUBSCHEMA.contains(keyword)) {
                    if (value.isArray()) {
                        walkArray(value, childPointer, false); // legacy tuple-form "items"
                    } else {
                        walk(value, childPointer, false);
                    }
                } else if (keyword.equals("dependencies") && value.isObject()) {
                    // draft-04/07: value is either a property-name array or a subschema.
                    for (Map.Entry<String, JsonNode> m : value.properties()) {
                        if (m.getValue().isObject()) {
                            walk(m.getValue(), childPointer + "/" + escape(m.getKey()), false);
                        }
                    }
                }
            }
        }

        private void walkArray(JsonNode array, String pointer, boolean nonDecimalAllowed) {
            int i = 0;
            for (JsonNode item : array) {
                walk(item, pointer + "/" + i++, nonDecimalAllowed);
            }
        }

        /** Applies rules 4 and 5 to the branches of an anyOf; returns whether it has a decimal branch. */
        private boolean checkAnyOf(JsonNode anyOf, String pointer) {
            List<JsonNode> branches = new ArrayList<>();
            boolean hasDecimal = false;
            for (JsonNode raw : anyOf) {
                JsonNode branch = resolve(raw);
                branches.add(branch);
                if (hasFormat(branch, "decimal")) hasDecimal = true;
            }
            for (int i = 0; i < branches.size(); i++) {
                JsonNode branch = branches.get(i);
                if (branch == null || !branch.isObject()) continue;
                String branchPointer = pointer + "/" + i;
                JsonNode enumNode = branch.get("enum");
                if (enumNode != null && !allNonEmptyStrings(enumNode)) {
                    out.add(new Violation(branchPointer, RULE_4_MESSAGE));
                }
                if (hasDecimal && enumNode == null && !branch.has("format")
                        && declaresType(branch.get("type"), "string")) {
                    out.add(new Violation(branchPointer, RULE_5_MESSAGE));
                }
            }
            return hasDecimal;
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
    }

    private static boolean hasFormat(JsonNode node, String format) {
        if (node == null || !node.isObject()) return false;
        JsonNode f = node.get("format");
        return f != null && f.isTextual() && format.equals(f.asText());
    }

    private static int nonNullTypeCount(JsonNode typeNode) {
        if (typeNode == null || !typeNode.isArray()) return 0;
        int n = 0;
        for (JsonNode t : typeNode) {
            if (!(t.isTextual() && "null".equals(t.asText()))) n++;
        }
        return n;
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

    private static boolean allNonEmptyStrings(JsonNode enumNode) {
        if (!enumNode.isArray()) return false;
        for (JsonNode v : enumNode) {
            if (!v.isTextual() || v.asText().isEmpty()) return false;
        }
        return true;
    }

    /** RFC 6901 token escaping. */
    private static String escape(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    /** CLI: prints one line per violation; exit status 1 if any were found. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: SchemaGuidelineChecker <schema.json>");
            System.exit(2);
        }
        List<Violation> violations = check(MAPPER.readTree(new File(args[0])));
        if (violations.isEmpty()) {
            System.out.println("OK: no guideline violations in " + args[0]);
            return;
        }
        System.err.println(violations.size() + " guideline violation(s) in " + args[0] + ":");
        for (Violation v : violations) {
            System.err.println("  " + v);
        }
        System.exit(1);
    }
}
