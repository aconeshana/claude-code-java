package com.claudecode.recipes;

import java.util.List;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.Markers;

/** Direct AST recipes for diamond operators inside casts that the general recipe cannot infer. */
public final class UseDiamondOperatorInTypeCastsRecipes extends Recipe {

    @Override
    public String getDisplayName() {
        return "Use diamond operator in cast LinkedHashMap copies";
    }

    @Override
    public String getDescription() {
        return "Replaces explicit String/Object constructor type arguments inside Map<String, Object> casts with the diamond operator.";
    }

    @Override
    public List<Recipe> getRecipeList() {
        return List.of(new LinkedHashMapStringObjectRecipe());
    }

    public static final class LinkedHashMapStringObjectRecipe extends Recipe {

        @Override
        public String getDisplayName() {
            return "Use diamond operator for a cast LinkedHashMap copy";
        }

        @Override
        public String getDescription() {
            return "Replace explicit String/Object constructor arguments with the diamond operator.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return Preconditions.check(
                new UsesType<>("java.util.LinkedHashMap", false),
                new JavaIsoVisitor<>() {
                    @Override
                    public J.TypeCast visitTypeCast(J.TypeCast typeCast, ExecutionContext ctx) {
                        J.TypeCast visited = super.visitTypeCast(typeCast, ctx);
                        if (!isStringObjectMap(visited.getType())) {
                            return visited;
                        }
                        if (!(visited.getExpression() instanceof J.NewClass newClass)
                                || !(newClass.getClazz() instanceof J.ParameterizedType parameterized)
                                || !TypeUtils.isOfClassType(
                                        parameterized.getType(), "java.util.LinkedHashMap")
                                || !hasExplicitStringObjectArgs(parameterized.getTypeParameters())
                                || newClass.getArguments().size() != 1) {
                            return visited;
                        }
                        Expression arg = newClass.getArguments().getFirst();
                        if (arg instanceof J.Empty || !isStringObjectMap(arg.getType())) {
                            return visited;
                        }
                        J.ParameterizedType diamond = parameterized.withTypeParameters(
                            List.of(new J.Empty(Tree.randomId(), Space.EMPTY, Markers.EMPTY)));
                        return visited.withExpression(newClass.withClazz(diamond));
                    }
                });
        }

        private static boolean isStringObjectMap(JavaType type) {
            if (!(type instanceof JavaType.Parameterized p)
                    || !TypeUtils.isAssignableTo("java.util.Map", p)
                    || p.getTypeParameters().size() != 2) {
                return false;
            }
            return TypeUtils.isString(p.getTypeParameters().get(0))
                && TypeUtils.isOfClassType(p.getTypeParameters().get(1), "java.lang.Object");
        }

        private static boolean hasExplicitStringObjectArgs(List<Expression> typeParams) {
            if (typeParams == null || typeParams.size() != 2) {
                return false;
            }
            return TypeUtils.isString(typeParams.get(0).getType())
                && TypeUtils.isOfClassType(typeParams.get(1).getType(), "java.lang.Object");
        }
    }
}
