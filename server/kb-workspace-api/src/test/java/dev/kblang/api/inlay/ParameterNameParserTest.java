package dev.kblang.api.inlay;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ParameterNameParserTest {

    @Test
    void bytecodeLookupRequiresExactDescriptorMatch() {
        Map<String, List<String>> parsed = Map.of(
                "api(Ljava/lang/String;)V", List.of("dependencyNotation")
        );

        assertEquals(
                List.of("dependencyNotation"),
                BytecodeParameterNameParser.lookup(parsed, "api", "(Ljava/lang/String;)", 1)
        );
        // Same method name and arity, different descriptor -> must NOT borrow wrong overload
        assertNull(BytecodeParameterNameParser.lookup(parsed, "api", "(Ljava/lang/Object;)", 1));
        assertNull(BytecodeParameterNameParser.lookup(parsed, "api", null, 1));
        assertNull(BytecodeParameterNameParser.lookup(parsed, "api", "", 1));
    }

    @Test
    void sourceParserOmitsArityKeysAndAmbiguousNormalizedSignatures() {
        String source = """
                class Sample {
                    void api(String dependencyNotation) {}
                    void api(Object dependencyObject) {}
                    void dup(java.util.List<String> firstNames) {}
                    void dup(com.other.List secondItems) {}
                }
                """;
        Map<String, List<String>> parsed = SourceParameterNameParser.parse(source);

        assertFalse(parsed.containsKey("api#1"), "SourceParameterNameParser must not emit name#arity keys");
        assertFalse(parsed.containsKey("dup#1"), "SourceParameterNameParser must not emit name#arity keys");
        assertEquals(List.of("dependencyNotation"), parsed.get("api(String)"));
        assertEquals(List.of("dependencyObject"), parsed.get("api(Object)"));
        assertNull(parsed.get("dup(List)"), "Colliding normalized signatures must be omitted");
    }
}
