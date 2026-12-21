package com.claudecode.recipes;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.ShortenFullyQualifiedTypeReferences;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

/**
 * Shortens fully qualified type references only when every simple type name in the compilation
 * unit resolves unambiguously.
 *
 * <p>The upstream recipe tracks one type per simple name. A later occurrence can overwrite an
 * earlier, different type, allowing an unsafe import when a top-level type and an inherited or
 * nested type share a simple name. This wrapper deliberately skips the whole compilation unit in
 * that uncommon case.
 */
public final class ShortenFullyQualifiedTypeReferencesSafely extends Recipe {

    @Override
    public String getDisplayName() {
        return "Shorten fully qualified type references safely";
    }

    @Override
    public String getDescription() {
        return "Adds imports for fully qualified type references only when no simple type name is ambiguous.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        TreeVisitor<?, ExecutionContext> delegate =
            new ShortenFullyQualifiedTypeReferences().getVisitor();
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree visit(Tree tree, ExecutionContext ctx, Cursor parent) {
                if (tree instanceof J.CompilationUnit compilationUnit
                        && containsAmbiguousTypeName(compilationUnit)) {
                    return compilationUnit;
                }
                return delegate.visit(tree, ctx, parent);
            }
        };
    }

    private boolean containsAmbiguousTypeName(J.CompilationUnit compilationUnit) {
        Map<String, String> firstFqnBySimpleName = new HashMap<>();
        AtomicBoolean ambiguous = new AtomicBoolean();
        new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, AtomicBoolean found) {
                if (found.get()) return identifier;
                collect(identifier.getType(), found);
                return found.get() ? identifier : super.visitIdentifier(identifier, found);
            }

            @Override
            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, AtomicBoolean found) {
                if (found.get()) return fieldAccess;
                collect(fieldAccess.getType(), found);
                return found.get() ? fieldAccess : super.visitFieldAccess(fieldAccess, found);
            }

            private void collect(JavaType type, AtomicBoolean found) {
                JavaType.FullyQualified fullyQualified = TypeUtils.asFullyQualified(type);
                if (fullyQualified != null) {
                    String fqn = fullyQualified.getFullyQualifiedName();
                    String prev = firstFqnBySimpleName.putIfAbsent(fullyQualified.getClassName(), fqn);
                    if (prev != null && !prev.equals(fqn)) {
                        found.set(true);
                    }
                }
            }
        }.visit(compilationUnit, ambiguous, new Cursor(null, compilationUnit));
        return ambiguous.get();
    }
}
