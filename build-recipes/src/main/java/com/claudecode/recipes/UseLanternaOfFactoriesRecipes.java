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
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

/**
 * Direct AST recipes that replace deprecated Lanterna constants/methods with their
 * behavior-identical non-deprecated equivalents without Refaster template matching overhead.
 */
public final class UseLanternaOfFactoriesRecipes extends Recipe {

    @Override
    public String getDisplayName() {
        return "Use Lanterna factory methods instead of deprecated constants/methods";
    }

    @Override
    public String getDescription() {
        return "Replaces deprecated TerminalPosition.TOP_LEFT_CORNER, TerminalSize.ZERO, and TextColor#toColor() with their behavior-identical equivalents.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(
            new TerminalPositionTopLeftCornerRecipe(),
            new TerminalSizeZeroRecipe(),
            new TextColorToColorRecipe());
    }

    public static final class TerminalPositionTopLeftCornerRecipe extends Recipe {
        private static final String FQN = "com.googlecode.lanterna.TerminalPosition";

        @Override
        public String getDisplayName() {
            return "Use TerminalPosition.of(0, 0) instead of the deprecated TOP_LEFT_CORNER constant";
        }

        @Override
        public String getDescription() {
            return "TOP_LEFT_CORNER is deprecated; TerminalPosition.of(0, 0) returns the same cached instance.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesType<>(FQN, false),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                        J visited = super.visitFieldAccess(fieldAccess, ctx);
                        if (!(visited instanceof J.FieldAccess fa)
                                || !"TOP_LEFT_CORNER".equals(fa.getSimpleName())
                                || !isOwnedBy(fa.getName().getFieldType(), fa.getTarget().getType(), FQN)) {
                            return visited;
                        }
                        return replaceWithOfZeroZero(fa);
                    }

                    @Override
                    public J visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                        J visited = super.visitIdentifier(identifier, ctx);
                        if (!(visited instanceof J.Identifier id)
                                || !"TOP_LEFT_CORNER".equals(id.getSimpleName())
                                || getCursor().getParentTreeCursor().getValue() instanceof J.FieldAccess
                                || !isOwnedBy(id.getFieldType(), null, FQN)) {
                            return visited;
                        }
                        maybeRemoveImport(FQN + ".TOP_LEFT_CORNER");
                        return replaceWithOfZeroZero(id);
                    }

                    private J replaceWithOfZeroZero(Expression node) {
                        maybeAddImport(FQN);
                        if (template == null) {
                            template = JavaTemplate.builder("TerminalPosition.of(0, 0)")
                                .imports(FQN)
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(node), node.getCoordinates().replace());
                    }
                });
        }
    }

    public static final class TerminalSizeZeroRecipe extends Recipe {
        private static final String FQN = "com.googlecode.lanterna.TerminalSize";

        @Override
        public String getDisplayName() {
            return "Use TerminalSize.of(0, 0) instead of the deprecated ZERO constant";
        }

        @Override
        public String getDescription() {
            return "ZERO is deprecated; TerminalSize.of(0, 0) returns the same cached instance.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesType<>(FQN, false),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                        J visited = super.visitFieldAccess(fieldAccess, ctx);
                        if (!(visited instanceof J.FieldAccess fa)
                                || !"ZERO".equals(fa.getSimpleName())
                                || !isOwnedBy(fa.getName().getFieldType(), fa.getTarget().getType(), FQN)) {
                            return visited;
                        }
                        return replaceWithOfZeroZero(fa);
                    }

                    @Override
                    public J visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                        J visited = super.visitIdentifier(identifier, ctx);
                        if (!(visited instanceof J.Identifier id)
                                || !"ZERO".equals(id.getSimpleName())
                                || getCursor().getParentTreeCursor().getValue() instanceof J.FieldAccess
                                || !isOwnedBy(id.getFieldType(), null, FQN)) {
                            return visited;
                        }
                        maybeRemoveImport(FQN + ".ZERO");
                        return replaceWithOfZeroZero(id);
                    }

                    private J replaceWithOfZeroZero(Expression node) {
                        maybeAddImport(FQN);
                        if (template == null) {
                            template = JavaTemplate.builder("TerminalSize.of(0, 0)")
                                .imports(FQN)
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(updateCursor(node), node.getCoordinates().replace());
                    }
                });
        }
    }

    public static final class TextColorToColorRecipe extends Recipe {
        private static final MethodMatcher TO_COLOR =
            new MethodMatcher("com.googlecode.lanterna.TextColor toColor()", true);

        @Override
        public String getDisplayName() {
            return "Inline TextColor#toColor() instead of calling the deprecated method";
        }

        @Override
        public String getDescription() {
            return "toColor() is deprecated to avoid a hard java.desktop dependency in lanterna itself; "
                + "all TextColor implementations define it as new Color(getRed(), getGreen(), getBlue()).";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(TO_COLOR),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        J visited = super.visitMethodInvocation(method, ctx);
                        if (!(visited instanceof J.MethodInvocation mi)
                                || !TO_COLOR.matches(mi)
                                || mi.getSelect() == null) {
                            return visited;
                        }
                        maybeAddImport("java.awt.Color");
                        if (template == null) {
                            template = JavaTemplate.builder(
                                    "new Color(#{c:any(com.googlecode.lanterna.TextColor)}.getRed(), "
                                        + "#{c}.getGreen(), #{c}.getBlue())")
                                .imports("java.awt.Color")
                                .javaParser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath()))
                                .build();
                        }
                        return template.apply(
                            updateCursor(mi), mi.getCoordinates().replace(), mi.getSelect());
                    }
                });
        }
    }

    private static boolean isOwnedBy(JavaType.Variable fieldType, JavaType targetType, String fqn) {
        if (fieldType != null && TypeUtils.isOfClassType(fieldType.getOwner(), fqn)) {
            return true;
        }
        return targetType != null && TypeUtils.isOfClassType(targetType, fqn);
    }
}
