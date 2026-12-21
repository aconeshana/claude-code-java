package com.claudecode.recipes;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class FastRefasterReplacementRecipesTest implements RewriteTest {

    @Test
    void diamondOperatorInCastLinkedHashMap() {
        rewriteRun(
            spec -> spec.recipe(new UseDiamondOperatorInTypeCastsRecipes.LinkedHashMapStringObjectRecipe()),
            java(
                """
                import java.util.LinkedHashMap;
                import java.util.Map;

                class Demo {
                    Map<String, Object> copy(Map<String, Object> source) {
                        return (Map<String, Object>) new LinkedHashMap<String, Object>(source);
                    }
                }
                """,
                """
                import java.util.LinkedHashMap;
                import java.util.Map;

                class Demo {
                    Map<String, Object> copy(Map<String, Object> source) {
                        return (Map<String, Object>) new LinkedHashMap<>(source);
                    }
                }
                """
            )
        );
    }

    @Test
    void lanternaOfFactoriesRewritesAllThreeForms() {
        rewriteRun(
            spec -> spec
                .recipe(new UseLanternaOfFactoriesRecipes())
                .parser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath())),
            java(
                """
                import com.googlecode.lanterna.TerminalPosition;
                import com.googlecode.lanterna.TerminalSize;
                import com.googlecode.lanterna.TextColor;
                import java.awt.Color;

                class Demo {
                    TerminalPosition pos() { return TerminalPosition.TOP_LEFT_CORNER; }
                    TerminalSize size() { return TerminalSize.ZERO; }
                    Color color(TextColor c) { return c.toColor(); }
                }
                """,
                """
                import com.googlecode.lanterna.TerminalPosition;
                import com.googlecode.lanterna.TerminalSize;
                import com.googlecode.lanterna.TextColor;
                import java.awt.Color;

                class Demo {
                    TerminalPosition pos() { return TerminalPosition.of(0, 0); }
                    TerminalSize size() { return TerminalSize.of(0, 0); }
                    Color color(TextColor c) { return new Color(c.getRed(), c.getGreen(), c.getBlue()); }
                }
                """
            )
        );
    }

    @Test
    void stringUtilsEmptyAndNotEmpty() {
        rewriteRun(
            spec -> spec
                .recipe(new UseStringUtilsEmptyRecipes())
                .parser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath())),
            java(
                """
                class Demo {
                    boolean a(String s) { return s == null || s.isEmpty(); }
                    boolean b(String s) { return s != null && !s.isEmpty(); }
                    boolean leaveAlone(String a, String b) { return a == null || b.isEmpty(); }
                }
                """,
                """
                import org.apache.commons.lang3.StringUtils;

                class Demo {
                    boolean a(String s) { return StringUtils.isEmpty(s); }
                    boolean b(String s) { return StringUtils.isNotEmpty(s); }
                    boolean leaveAlone(String a, String b) { return a == null || b.isEmpty(); }
                }
                """
            )
        );
    }

    @Test
    void streamOfStringSplit() {
        rewriteRun(
            spec -> spec.recipe(new UseStreamOfRecipes.StringSplitRecipe()),
            java(
                """
                import java.util.List;
                import java.util.stream.Stream;

                class Demo {
                    Stream<String> words(String text) {
                        return List.of(text.split(",")).stream();
                    }
                }
                """,
                """
                import java.util.stream.Stream;

                class Demo {
                    Stream<String> words(String text) {
                        return Stream.of(text.split(","));
                    }
                }
                """
            )
        );
    }

    @Test
    void stringContainsIndexOf() {
        rewriteRun(
            spec -> spec
                .recipe(new UseStringContainsRecipes())
                .parser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath())),
            java(
                """
                class Demo {
                    boolean missing(String text, String needle) { return text.indexOf(needle) < 0; }
                    boolean present(String text, String needle) { return text.indexOf(needle) >= 0; }
                }
                """,
                """
                import org.apache.commons.lang3.Strings;

                class Demo {
                    boolean missing(String text, String needle) { return !Strings.CS.contains(text, needle); }
                    boolean present(String text, String needle) { return Strings.CS.contains(text, needle); }
                }
                """
            )
        );
    }

    @Test
    void containsAllFromStreamAllMatch() {
        rewriteRun(
            spec -> spec.recipe(new UseContainsAllRecipes.StreamAllMatchContainsRecipe()),
            java(
                """
                import java.util.Collection;

                class Demo {
                    boolean hasAll(Collection<String> items, Collection<String> container) {
                        return items.stream().allMatch(container::contains);
                    }
                }
                """,
                """
                import java.util.Collection;

                class Demo {
                    boolean hasAll(Collection<String> items, Collection<String> container) {
                        return container.containsAll(items);
                    }
                }
                """
            )
        );
    }

    @Test
    void stringUtilsBlankForms() {
        rewriteRun(
            spec -> spec
                .recipe(new UseStringUtilsBlankRecipes())
                .parser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath())),
            java(
                """
                class Demo {
                    boolean a(String s) { return s == null || s.isBlank(); }
                    boolean b(String s) { return s != null && !s.isBlank(); }
                    boolean c(String s) { return s.isBlank(); }
                    boolean d(String s) { return !s.isBlank(); }
                }
                """,
                """
                import org.apache.commons.lang3.StringUtils;

                class Demo {
                    boolean a(String s) { return StringUtils.isBlank(s); }
                    boolean b(String s) { return StringUtils.isNotBlank(s); }
                    boolean c(String s) { return StringUtils.isBlank(s); }
                    boolean d(String s) { return StringUtils.isNotBlank(s); }
                }
                """
            )
        );
    }
}
