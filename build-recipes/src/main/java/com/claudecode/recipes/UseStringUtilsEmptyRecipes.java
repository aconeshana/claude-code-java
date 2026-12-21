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
 * Direct AST recipes that fold explicit {@code null} checks around {@link String#isEmpty} into
 * null-safe Apache Commons Lang3 {@code StringUtils.isEmpty} / {@code StringUtils.isNotEmpty}.
 */
public final class UseStringUtilsEmptyRecipes extends Recipe {

    private static final MethodMatcher STRING_IS_EMPTY =
        new MethodMatcher("java.lang.String isEmpty()");

    @Override
    public String getDisplayName() {
        return "Absorb null check into StringUtils.isEmpty / isNotEmpty";
    }

    @Override
    public String getDescription() {
        return "Replaces `s == null || s.isEmpty()` and `s != null && !s.isEmpty()` with StringUtils helpers.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(new NullOrEmptyRecipe(), new NotNullAndNotEmptyRecipe());
    }

    public static final class NullOrEmptyRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Absorb null check into StringUtils.isEmpty";
        }

        @Override
        public String getDescription() {
            return "Replace `s == null || s.isEmpty()` with `StringUtils.isEmpty(s)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_EMPTY),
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
                        Expression emptyTarget = extractIsEmptyReceiver(b.getRight());
                        if (emptyTarget == null || !SemanticallyEqual.areEqual(nullChecked, emptyTarget)) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isEmpty(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(b), b.getCoordinates().replace(), nullChecked);
                    }
                });
        }
    }

    public static final class NotNullAndNotEmptyRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Absorb null check into StringUtils.isNotEmpty";
        }

        @Override
        public String getDescription() {
            return "Replace `s != null && !s.isEmpty()` with `StringUtils.isNotEmpty(s)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STRING_IS_EMPTY),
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
                        Expression emptyTarget = extractIsEmptyReceiver(unary.getExpression());
                        if (emptyTarget == null || !SemanticallyEqual.areEqual(nullChecked, emptyTarget)) {
                            return visited;
                        }
                        maybeAddImport("org.apache.commons.lang3.StringUtils");
                        if (template == null) {
                            template = JavaTemplate.builder("StringUtils.isNotEmpty(#{any(java.lang.String)})")
                                .imports("org.apache.commons.lang3.StringUtils")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(b), b.getCoordinates().replace(), nullChecked);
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

    private static Expression extractIsEmptyReceiver(Expression expr) {
        Expression unwrapped = expr.unwrap();
        if (!(unwrapped instanceof J.MethodInvocation mi)
                || !STRING_IS_EMPTY.matches(mi)
                || mi.getSelect() == null) {
            return null;
        }
        return mi.getSelect().unwrap();
    }

    private static boolean isNullLiteral(Expression expr) {
        return expr.unwrap() instanceof J.Literal literal && literal.getValue() == null;
    }
}
