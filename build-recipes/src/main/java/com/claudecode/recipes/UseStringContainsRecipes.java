package com.claudecode.recipes;

import java.util.List;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;

/** Direct AST recipes that replace substring {@code indexOf} checks with {@code Strings.CS}. */
public final class UseStringContainsRecipes extends Recipe {

    private static final MethodMatcher STRING_INDEX_OF =
        new MethodMatcher("java.lang.String indexOf(java.lang.String)");

    @Override
    public String getDisplayName() {
        return "Use Strings.CS.contains for substring indexOf checks";
    }

    @Override
    public String getDescription() {
        return "Replaces `text.indexOf(search) < 0` and `text.indexOf(search) >= 0` with Strings.CS.contains.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(new IndexOfLessThanZeroRecipe(), new IndexOfGreaterThanOrEqualToZeroRecipe());
    }

    public static final class IndexOfLessThanZeroRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use String.contains for a missing substring";
        }

        @Override
        public String getDescription() {
            return "Replace `text.indexOf(search) < 0` with `!Strings.CS.contains(text, search)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_INDEX_OF),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitBinary(J.Binary binary, ExecutionContext ctx) {
                        J visited = super.visitBinary(binary, ctx);
                        if (!(visited instanceof J.Binary b)
                                || b.getOperator() != J.Binary.Type.LessThan
                                || !isZeroLiteral(b.getRight())) {
                            return visited;
                        }
                        J.MethodInvocation indexOf = matchStringIndexOf(b.getLeft());
                        if (indexOf == null) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.Strings");
                        if (template == null) {
                            template = JavaTemplate.builder(
                                    "!Strings.CS.contains(#{any(java.lang.String)}, #{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.Strings")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(
                            updateCursor(b), b.getCoordinates().replace(),
                            indexOf.getSelect(), indexOf.getArguments().getFirst());
                    }
                });
        }
    }

    public static final class IndexOfGreaterThanOrEqualToZeroRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use String.contains for a present substring";
        }

        @Override
        public String getDescription() {
            return "Replace `text.indexOf(search) >= 0` with `Strings.CS.contains(text, search)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_INDEX_OF),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitBinary(J.Binary binary, ExecutionContext ctx) {
                        J visited = super.visitBinary(binary, ctx);
                        if (!(visited instanceof J.Binary b)
                                || b.getOperator() != J.Binary.Type.GreaterThanOrEqual
                                || !isZeroLiteral(b.getRight())) {
                            return visited;
                        }
                        J.MethodInvocation indexOf = matchStringIndexOf(b.getLeft());
                        if (indexOf == null) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.Strings");
                        if (template == null) {
                            template = JavaTemplate.builder(
                                    "Strings.CS.contains(#{any(java.lang.String)}, #{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.Strings")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(
                            updateCursor(b), b.getCoordinates().replace(),
                            indexOf.getSelect(), indexOf.getArguments().getFirst());
                    }
                });
        }
    }

    private static J.MethodInvocation matchStringIndexOf(Expression expr) {
        if (!(expr.unwrap() instanceof J.MethodInvocation mi)
                || !STRING_INDEX_OF.matches(mi)
                || mi.getSelect() == null
                || mi.getArguments().size() != 1) {
            return null;
        }
        return mi;
    }

    private static boolean isZeroLiteral(Expression expr) {
        return expr.unwrap() instanceof J.Literal lit
            && lit.getValue() instanceof Number n
            && n.longValue() == 0L;
    }
}
