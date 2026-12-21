package com.claudecode.recipes;

import java.util.List;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;

/** Direct AST recipe for safe stream-factory cleanup of {@link String#split(String)} arrays. */
public final class UseStreamOfRecipes extends Recipe {

    private static final MethodMatcher COLLECTION_STREAM =
        new MethodMatcher("java.util.Collection stream()", true);
    private static final MethodMatcher LIST_OF =
        new MethodMatcher("java.util.List of(..)");
    private static final MethodMatcher STRING_SPLIT =
        new MethodMatcher("java.lang.String split(java.lang.String)");

    @Override
    public String getDisplayName() {
        return "Use Stream.of for String.split results";
    }

    @Override
    public String getDescription() {
        return "Replace `List.of(text.split(regex)).stream()` with `Stream.of(text.split(regex))`.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(new StringSplitRecipe());
    }

    public static final class StringSplitRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use Stream.of for String.split results";
        }

        @Override
        public String getDescription() {
            return "Replace `List.of(text.split(regex)).stream()` with `Stream.of(text.split(regex))`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                Preconditions.and(
                    new UsesMethod<>(LIST_OF),
                    new UsesMethod<>(STRING_SPLIT)),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        J visited = super.visitMethodInvocation(method, ctx);
                        if (!(visited instanceof J.MethodInvocation streamCall)
                                || !COLLECTION_STREAM.matches(streamCall)
                                || !(streamCall.getSelect() instanceof J.MethodInvocation listOfCall)
                                || !LIST_OF.matches(listOfCall)
                                || listOfCall.getArguments().size() != 1) {
                            return visited;
                        }
                        Expression arg = listOfCall.getArguments().getFirst();
                        if (!(arg instanceof J.MethodInvocation splitCall)
                                || !STRING_SPLIT.matches(splitCall)) {
                            return visited;
                        }
                        maybeAddImport("java.util.stream.Stream");
                        maybeRemoveImport("java.util.List");
                        if (template == null) {
                            template = JavaTemplate.builder("Stream.of(#{any(java.lang.String[])})")
                                .imports("java.util.stream.Stream")
                                .build();
                        }
                        return template.apply(
                            updateCursor(streamCall), streamCall.getCoordinates().replace(), splitCall);
                    }
                });
        }
    }
}
