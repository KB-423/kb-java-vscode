package dev.kblang.semantic;

import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VariableNameSuggesterTest {

    @Test
    void suggestsCamelCaseAndSuffixesForFieldAndLocalTypes() {
        List<String> stringNames = VariableNameSuggester.suggest("    private String ")
                .stream().map(CompletionItem::getLabel).toList();
        assertEquals(List.of("string", "s"), stringNames);

        List<String> serviceNames = VariableNameSuggester.suggest("    private GradleServiceImpl ")
                .stream().map(CompletionItem::getLabel).toList();
        assertEquals(List.of("gradleServiceImpl", "serviceImpl", "impl", "g"), serviceNames);

        List<String> prefixed = VariableNameSuggester.suggest("    GradleServiceImpl g")
                .stream().map(CompletionItem::getLabel).toList();
        assertEquals(List.of("gradleServiceImpl", "g"), prefixed);

        List<String> constantNames = VariableNameSuggester.suggest("    private static final GradleServiceImpl ")
                .stream().map(CompletionItem::getLabel).toList();
        assertTrue(constantNames.contains("GRADLE_SERVICE_IMPL"));
        assertTrue(constantNames.contains("gradleServiceImpl"));
    }

    @Test
    void ignoresKeywordsLikeReturn() {
        assertTrue(VariableNameSuggester.suggest("        return s").isEmpty());
    }
}
