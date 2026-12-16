package dev.kblang.semantic;

import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdeaJavaFormatterTest {

    private static final FormattingOptions LSP_4_SPACES = new FormattingOptions(4, true);

    @Test
    void defaultStyleIsIdeaAndProducesZeroDiffOnIdeaFormattedFile() {
        assertEquals("idea", JavaCodeFormatter.FormatSettings.defaults().style());
        assertTrue(JavaCodeFormatter.FormatSettings.defaults().fixImports());

        String ideaFormatted = """
                package com.example.service;

                import com.example.model.User;
                import org.springframework.stereotype.Service;

                import javax.sql.DataSource;
                import java.util.Collections;
                import java.util.List;
                import java.util.Map;

                import static java.util.Collections.emptyList;

                /**
                 * 用户业务服务实现类
                 * 支持超长说明文字不强制换行，保留开发者原有排版结构，避免从 IntelliJ IDEA 切换后产生大量格式化差异。
                 *
                 * @author dev
                 */
                @Service
                public class UserService {

                    private final DataSource dataSource;
                    private User currentUser;
                    private static final int[] DEFAULT_PORTS = new int[]{8080, 8443};
                    private static final String LONG_SQL = "SELECT id, username, department_name, region_code, status FROM sys_user WHERE deleted = 0 AND status = 1 ORDER BY create_time DESC";


                    public UserService(DataSource dataSource) {
                        this.dataSource = dataSource;
                    }

                    public UserService() {}

                    public <T extends Comparable<T>> List<Map<String, List<T>>> process(
                            List<T> items,
                            boolean active,
                            int limit
                    ) {
                        if (items == null || items.isEmpty()) {
                            return emptyList();
                        }
                        int count = 0;
                        for (int i = 0; i < limit && i < items.size(); i++) {
                            if (i > 0 && count < limit) {
                                count++;
                            }
                        }
                        int shifted = count >> 1;
                        int neg = -1;
                        boolean ok = !active ? (shifted >= 0) : (neg < 0);
                //        System.out.println("commented out at column 0");
                        List<String> mapped = items.stream()
                                .filter(item -> item != null)
                                .map(item -> {
                                    String label = item.toString();
                                    return label.trim();
                                })
                                .toList();
                        mapped.forEach(s -> { System.out.println(s); });

                        switch (limit) {
                            case 0:
                            case 1:
                                break;
                            default:
                                System.out.println(ok ? "yes" : "no");
                                break;
                        }

                        String json = \"\"\"
                                {
                                    "key": "value",
                                    "keep":   "verbatim"
                                }
                                \"\"\";
                        for (String s : mapped) {
                            if (s.equals(json)) {
                                return Collections.emptyList();
                            }
                        }
                        return Collections.emptyList();
                    }
                }
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                ideaFormatted, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        if (!edits.isEmpty()) {
            assertEquals(ideaFormatted, edits.get(0).getNewText(),
                    "IDEA-formatted file should produce ZERO diff under default IDEA style");
        }
    }

    @Test
    void formatsMessyCodeIntoIdeaStyleAndOrganizesImports() {
        String messy = """
                package demo;
                import static java.util.Collections.emptyList;
                import java.util.Map;
                import java.util.List;
                import com.acme.Foo;
                public class Demo{void f(int a,int b){int c=a+b;if(a<b&&c>0){List<String> x=emptyList();Foo y=null;}}}
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                messy, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertFalse(edits.isEmpty());
        String out = edits.get(0).getNewText();

        String expected = """
                package demo;

                import com.acme.Foo;

                import java.util.List;

                import static java.util.Collections.emptyList;

                public class Demo {
                    void f(int a, int b) {
                        int c = a + b;
                        if (a < b && c > 0) {
                            List<String> x = emptyList();
                            Foo y = null;
                        }
                    }
                }
                """;
        assertEquals(expected, out);
    }

    @Test
    void rangeFormatOnlyTouchesSelectedLines() {
        String src = """
                package demo;

                public class RangeDemo {
                    int a=1+2;
                    int b=3+4;
                    int c=5+6;
                }
                """;

        // Format only line 4 (`    int b=3+4;`)
        Range line4 = new Range(new Position(4, 0), new Position(4, 14));
        List<TextEdit> edits = JavaCodeFormatter.rangeFormat(
                src, line4, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertFalse(edits.isEmpty());
        String out = edits.get(0).getNewText();
        assertTrue(out.contains("    int a=1+2;"), "Line outside selection must stay untouched:\n" + out);
        assertTrue(out.contains("    int b = 3 + 4;"), "Selected line should be formatted:\n" + out);
        assertTrue(out.contains("    int c=5+6;"), "Line outside selection must stay untouched:\n" + out);
    }
}
