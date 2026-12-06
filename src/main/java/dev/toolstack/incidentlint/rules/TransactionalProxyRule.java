package dev.toolstack.incidentlint.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import dev.toolstack.incidentlint.Finding;
import dev.toolstack.incidentlint.Rule;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Spring applies @Transactional through a proxy. Two ways that silently goes wrong:
 *
 * <ul>
 *   <li><b>TX001</b> a method calls a @Transactional method on {@code this}. The call never reaches the
 *       proxy, so no transaction starts (or its propagation, e.g. REQUIRES_NEW, is ignored).</li>
 *   <li><b>TX002</b> @Transactional on a private, static or final method. The proxy can't intercept it.</li>
 * </ul>
 *
 * Incident #003: the refund crashed halfway, the money still left, and nothing rolled back.
 */
public final class TransactionalProxyRule implements Rule {

    private static final String LEARN = "https://github.com/toolstackdev/production-incident-room/tree/main/003-transactional-self-call";
    private static final Set<String> NEW_TX_PROPAGATION = Set.of("REQUIRES_NEW", "NOT_SUPPORTED", "NEVER", "NESTED");

    @Override
    public String id() {
        return "TX";
    }

    @Override
    public List<Finding> check(CompilationUnit unit, Path file) {
        List<Finding> out = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            if (type.isInterface()) {
                continue;
            }
            boolean classTx = transactional(type.getAnnotations()).isPresent();
            List<MethodDeclaration> methods = type.getMethods();

            for (MethodDeclaration m : methods) {
                if (transactional(m.getAnnotations()).isPresent() && (m.isPrivate() || m.isStatic() || m.isFinal())) {
                    String kind = m.isPrivate() ? "private" : m.isStatic() ? "static" : "final";
                    out.add(new Finding("TX002", file, line(m),
                            "@Transactional on %s method %s() is ignored: the Spring proxy can't intercept it."
                                    .formatted(kind, m.getNameAsString()),
                            "make it a public (or, on Spring 6+, protected/package-private) instance method on a bean, "
                                    + "called from another bean",
                            LEARN));
                }
            }

            for (MethodDeclaration caller : methods) {
                boolean callerTx = classTx || transactional(caller.getAnnotations()).isPresent();
                for (MethodCallExpr call : caller.findAll(MethodCallExpr.class)) {
                    boolean onThis = call.getScope().map(s -> s instanceof ThisExpr).orElse(true);
                    if (!onThis || enclosingType(call) != type) {
                        continue;   // a call on another object, or inside an anonymous/local class
                    }
                    for (MethodDeclaration callee : methods) {
                        if (callee == caller || !callee.getNameAsString().equals(call.getNameAsString())
                                || callee.getParameters().size() != call.getArguments().size()) {
                            continue;
                        }
                        Optional<AnnotationExpr> tx = transactional(callee.getAnnotations());
                        if (tx.isEmpty()) {
                            continue;
                        }
                        String propagation = propagation(tx.get());
                        if (NEW_TX_PROPAGATION.contains(propagation)) {
                            out.add(selfCall(file, call, caller, callee,
                                    "its propagation = %s is ignored: no new transaction is started.".formatted(propagation)));
                        } else if (!callerTx) {
                            out.add(selfCall(file, call, caller, callee,
                                    "no transaction is started, so nothing will roll back if it fails."));
                        }
                    }
                }
            }
        }
        return out;
    }

    private static Finding selfCall(Path file, MethodCallExpr call, MethodDeclaration caller, MethodDeclaration callee, String what) {
        return new Finding("TX001", file, line(call),
                "%s() calls @Transactional %s() on `this`, which skips the Spring proxy: %s"
                        .formatted(caller.getNameAsString(), callee.getNameAsString(), what),
                "move %s() into its own bean and call it through that bean, or put @Transactional on %s()"
                        .formatted(callee.getNameAsString(), caller.getNameAsString()),
                LEARN);
    }

    static Optional<AnnotationExpr> transactional(List<AnnotationExpr> annotations) {
        // org.springframework.transaction.annotation.Transactional or jakarta.transaction.Transactional
        return annotations.stream().filter(a -> a.getName().getIdentifier().equals("Transactional")).findFirst();
    }

    private static String propagation(AnnotationExpr tx) {
        if (tx instanceof NormalAnnotationExpr normal) {
            return normal.getPairs().stream()
                    .filter(p -> p.getNameAsString().equals("propagation"))
                    .map(p -> p.getValue().toString().replace("Propagation.", ""))
                    .findFirst().orElse("REQUIRED");
        }
        return "REQUIRED";
    }

    /** The class whose `this` a call refers to: anonymous classes and local classes have their own. */
    private static Node enclosingType(Node node) {
        Node n = node.getParentNode().orElse(null);
        while (n != null) {
            if (n instanceof TypeDeclaration<?> || (n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent())) {
                return n;
            }
            n = n.getParentNode().orElse(null);
        }
        return null;
    }

    private static int line(Node n) {
        return n.getBegin().map(p -> p.line).orElse(0);
    }
}
