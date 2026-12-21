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
import org.openrewrite.java.tree.J;

/** Direct AST recipe that replaces stream membership tests with {@code Collection.containsAll}. */
public final class UseContainsAllRecipes extends Recipe {

    private static final MethodMatcher STREAM_ALL_MATCH =
        new MethodMatcher("java.util.stream.Stream allMatch(java.util.function.Predicate)", true);
    private static final MethodMatcher COLLECTION_STREAM =
        new MethodMatcher("java.util.Collection stream()", true);
    private static final MethodMatcher COLLECTION_CONTAINS =
        new MethodMatcher("java.util.Collection contains(java.lang.Object)", true);

    @Override
    public String getDisplayName() {
        return "Use Collection.containsAll";
    }

    @Override
    public String getDescription() {
        return "Replace `items.stream().allMatch(container::contains)` with `container.containsAll(items)`.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(new StreamAllMatchContainsRecipe());
    }

    public static final class StreamAllMatchContainsRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Use Collection.containsAll";
        }

        @Override
        public String getDescription() {
            return "Replace `items.stream().allMatch(container::contains)` with `container.containsAll(items)`.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesMethod<>(STREAM_ALL_MATCH),
                new JavaVisitor<>() {
                    private JavaTemplate template;

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        J visited = super.visitMethodInvocation(method, ctx);
                        if (!(visited instanceof J.MethodInvocation allMatch)
                                || !STREAM_ALL_MATCH.matches(allMatch)
                                || !(allMatch.getSelect() instanceof J.MethodInvocation streamCall)
                                || !COLLECTION_STREAM.matches(streamCall)
                                || streamCall.getSelect() == null
                                || allMatch.getArguments().size() != 1
                                || !(allMatch.getArguments().getFirst() instanceof J.MemberReference ref)
                                || ref.getMethodType() == null
                                || !COLLECTION_CONTAINS.matches(ref)) {
                            return visited;
                        }
                        if (template == null) {
                            template = JavaTemplate.builder(
                                    "#{any(java.util.Collection)}.containsAll(#{any(java.util.Collection)})")
                                .build();
                        }
                        return template.apply(
                            updateCursor(allMatch), allMatch.getCoordinates().replace(),
                            ref.getContaining(), streamCall.getSelect());
                    }
                });
        }
    }
}
