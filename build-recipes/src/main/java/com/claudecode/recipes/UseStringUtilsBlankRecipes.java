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
import org.openrewrite.java.search.SemanticallyEqual;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

/**
 * Direct AST recipes that replace {@link String#isBlank()} and explicit null-guarded forms with
 * null-safe Apache Commons Lang3 {@code StringUtils.isBlank} / {@code StringUtils.isNotBlank}.
 */
public final class UseStringUtilsBlankRecipes extends Recipe {

    private static final MethodMatcher STRING_IS_BLANK =
        new MethodMatcher("java.lang.String isBlank()");

    @Override
    public String getDisplayName() {
        return "Use StringUtils.isBlank / isNotBlank";
    }

    @Override
    public String getDescription() {
        return "Replaces String#isBlank() and null-guarded combinations with null-safe StringUtils helpers.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(
            new NullOrBlankRecipe(),
            new NotNullAndNotBlankRecipe(),
            new IsNotBlankRecipe(),
            new IsBlankRecipe());
    }

    public static final class NullOrBlankRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Absorb null check into StringUtils.isBlank";
        }

        @Override
        public String getDescription() {
            return "Replace `s == null || s.isBlank()` with `StringUtils.isBlank(s)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_BLANK),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitBinary(J.Binary binary, ExecutionContext ctx) {
                        J visited = super.visitBinary(binary, ctx);
                        if (!(visited instanceof J.Binary b) || b.getOperator() != J.Binary.Type.Or) {
                            return visited;
                        }
                        Expression nullChecked = extractNullComparedExpr(b.getLeft(), J.Binary.Type.Equal);
                        if (nullChecked == null || !TypeUtils.isString(nullChecked.getType())) {
                            return visited;
                        }
                        Expression blankTarget = extractIsBlankReceiver(b.getRight());
                        if (blankTarget == null || !SemanticallyEqual.areEqual(nullChecked, blankTarget)) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isBlank(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(b), b.getCoordinates().replace(), nullChecked);
                    }
                });
        }
    }

    public static final class NotNullAndNotBlankRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Absorb null check into StringUtils.isNotBlank";
        }

        @Override
        public String getDescription() {
            return "Replace `s != null && !s.isBlank()` with `StringUtils.isNotBlank(s)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_BLANK),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitBinary(J.Binary binary, ExecutionContext ctx) {
                        J visited = super.visitBinary(binary, ctx);
                        if (!(visited instanceof J.Binary b) || b.getOperator() != J.Binary.Type.And) {
                            return visited;
                        }
                        Expression nullChecked = extractNullComparedExpr(b.getLeft(), J.Binary.Type.NotEqual);
                        if (nullChecked == null || !TypeUtils.isString(nullChecked.getType())) {
                            return visited;
                        }
                        Expression right = b.getRight().unwrap();
                        if (!(right instanceof J.Unary unary)
                                || unary.getOperator() != J.Unary.Type.Not) {
                            return visited;
                        }
                        Expression blankTarget = extractIsBlankReceiver(unary.getExpression());
                        if (blankTarget == null || !SemanticallyEqual.areEqual(nullChecked, blankTarget)) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isNotBlank(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(b), b.getCoordinates().replace(), nullChecked);
                    }
                });
        }
    }

    public static final class IsBlankRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use StringUtils.isBlank";
        }

        @Override
        public String getDescription() {
            return "Replace `String#isBlank()` with null-safe `StringUtils.isBlank(String)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_BLANK),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        J visited = super.visitMethodInvocation(method, ctx);
                        if (!(visited instanceof J.MethodInvocation mi)
                                || !STRING_IS_BLANK.matches(mi)
                                || mi.getSelect() == null) {
                            return visited;
                        }
                        Object parent = getCursor().getParentTreeCursor().getValue();
                        if (parent instanceof J.Unary u && u.getOperator() == J.Unary.Type.Not) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isBlank(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(mi), mi.getCoordinates().replace(), mi.getSelect());
                    }
                });
        }
    }

    public static final class IsNotBlankRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use StringUtils.isNotBlank";
        }

        @Override
        public String getDescription() {
            return "Replace `!String#isBlank()` with null-safe `StringUtils.isNotBlank(String)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_BLANK),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitUnary(J.Unary unary, ExecutionContext ctx) {
                        J visited = super.visitUnary(unary, ctx);
                        if (!(visited instanceof J.Unary u) || u.getOperator() != J.Unary.Type.Not) {
                            return visited;
                        }
                        Expression target = extractIsBlankReceiver(u.getExpression());
                        if (target == null) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isNotBlank(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(u), u.getCoordinates().replace(), target);
                    }
                });
        }
    }

    private static Expression extractNullComparedExpr(Expression expr, J.Binary.Type expectedOp) {
        Expression unwrapped = expr.unwrap();
        if (!(unwrapped instanceof J.Binary cmp) || cmp.getOperator() != expectedOp) {
            return null;
        }
        if (isNullLiteral(cmp.getRight())) {
            return cmp.getLeft().unwrap();
        }
        if (isNullLiteral(cmp.getLeft())) {
            return cmp.getRight().unwrap();
        }
        return null;
    }

    private static Expression extractIsBlankReceiver(Expression expr) {
        Expression unwrapped = expr.unwrap();
        if (!(unwrapped instanceof J.MethodInvocation mi)
                || !STRING_IS_BLANK.matches(mi)
                || mi.getSelect() == null) {
            return null;
        }
        return mi.getSelect().unwrap();
    }

    private static boolean isNullLiteral(Expression expr) {
        return expr.unwrap() instanceof J.Literal literal && literal.getValue() == null;
    }
}
