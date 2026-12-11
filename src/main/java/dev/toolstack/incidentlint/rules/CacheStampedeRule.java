package dev.toolstack.incidentlint.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import dev.toolstack.incidentlint.Finding;
import dev.toolstack.incidentlint.Rule;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * <b>CS001</b> A cache miss that loads from a slow source and stores the result, with nothing stopping every
 * concurrent request from doing the same load at once. When a popular key expires, N requests all miss and all
 * hit the database together.
 *
 * Incident #006: one expired key, 1,000 requests, the connection pool ran dry. Two shapes are detected:
 * a cache-named map or cache whose miss branch does {@code put(k, load())}, and a cache-named class whose method
 * returns a cached field, otherwise loads and assigns the field. Methods that use computeIfAbsent, a lock,
 * synchronized, or a CompletableFuture are treated as protected.
 */
public final class CacheStampedeRule implements Rule {

    private static final String LEARN = "https://github.com/toolstackdev/production-incident-room/tree/main/006-cache-stampede";
    private static final Set<String> PROTECTION = Set.of("computeIfAbsent", "compute", "lock", "lockInterruptibly", "tryLock",
            "supplyAsync", "runAsync", "getOrLoad", "load");

    @Override
    public String id() {
        return "CS";
    }

    @Override
    public List<Finding> check(CompilationUnit unit, Path file) {
        List<Finding> out = new ArrayList<>();
        for (CallableDeclaration<?> m : unit.findAll(CallableDeclaration.class)) {
            if ((m instanceof MethodDeclaration md && md.isSynchronized()) || protectedBody(m)) {
                continue;
            }
            Map<String, String> readFrom = new HashMap<>();   // local -> receiver/field it was read from
            for (VariableDeclarator v : m.findAll(VariableDeclarator.class)) {
                v.getInitializer().ifPresent(init -> {
                    String from = init instanceof MethodCallExpr c && c.getNameAsString().startsWith("get") ? c.getScope().map(CheckThenActRule::leaf).orElse(null)
                            : init instanceof NameExpr n ? n.getNameAsString()
                            : init instanceof FieldAccessExpr f ? f.getNameAsString() : null;
                    if (from != null) {
                        readFrom.put(v.getNameAsString(), from);
                    }
                });
            }
            for (IfStmt ifs : m.findAll(IfStmt.class)) {
                mapShape(ifs, readFrom, file, out);
            }
            fieldShape(m, readFrom, file, out);
        }
        return out;
    }

    /** `if (cache.get(k) == null) { ... cache.put(k, load()) }` where the receiver is named like a cache. */
    private void mapShape(IfStmt ifs, Map<String, String> readFrom, Path file, List<Finding> out) {
        String x = missOf(ifs.getCondition(), readFrom);
        if (x == null || !x.toLowerCase(Locale.ROOT).contains("cache")) {
            return;
        }
        for (MethodCallExpr put : ifs.getThenStmt().findAll(MethodCallExpr.class)) {
            if (put.getNameAsString().equals("put") && put.getScope().map(s -> x.equals(CheckThenActRule.leaf(s))).orElse(false)
                    && put.getArguments().size() == 2 && loads(put.getArgument(1), ifs, x)) {
                out.add(finding(file, put, "the miss branch of %s loads a value and puts it back with nothing stopping concurrent requests from loading the same key at once".formatted(x)));
                return;
            }
        }
    }

    /** Class named *Cache*: `v = field; if (v != null) return v; ...; field = load();` */
    private void fieldShape(CallableDeclaration<?> m, Map<String, String> readFrom, Path file, List<Finding> out) {
        Node owner = m.getParentNode().orElse(null);
        if (!(owner instanceof ClassOrInterfaceDeclaration c) || !c.getNameAsString().toLowerCase(Locale.ROOT).contains("cache")) {
            return;
        }
        for (IfStmt ifs : m.findAll(IfStmt.class)) {
            Expression cond = ifs.getCondition();
            if (!(cond instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                    && (b.getRight() instanceof NullLiteralExpr || b.getLeft() instanceof NullLiteralExpr))) {
                continue;
            }
            Expression checked = b.getRight() instanceof NullLiteralExpr ? b.getLeft() : b.getRight();
            String field = checked instanceof NameExpr n ? readFrom.getOrDefault(n.getNameAsString(), n.getNameAsString())
                    : checked instanceof FieldAccessExpr f ? f.getNameAsString() : null;
            if (field == null) {
                continue;
            }
            for (AssignExpr a : m.findAll(AssignExpr.class)) {
                String target = a.getTarget() instanceof NameExpr n ? n.getNameAsString()
                        : a.getTarget() instanceof FieldAccessExpr f ? f.getNameAsString() : null;
                if (field.equals(target) && loads(a.getValue(), ifs, field)) {
                    out.add(finding(file, a, "%s() returns the cached %s, otherwise loads and assigns it with no single-flight: every request that misses runs the load".formatted(((MethodDeclaration) m).getNameAsString(), field)));
                    return;
                }
            }
        }
    }

    /** True if the value is (or was assigned from) a method call that is not on the cache itself. */
    private static boolean loads(Expression value, Node scope, String cache) {
        if (value instanceof MethodCallExpr c) {
            return c.getScope().map(s -> !cache.equals(CheckThenActRule.leaf(s))).orElse(true);
        }
        if (value instanceof NameExpr n) {
            Node root = scope.findAncestor(CallableDeclaration.class).map(x -> (Node) x).orElse(scope);
            for (VariableDeclarator v : root.findAll(VariableDeclarator.class)) {
                if (v.getNameAsString().equals(n.getNameAsString()) && v.getInitializer().isPresent()
                        && v.getInitializer().get() instanceof MethodCallExpr c) {
                    return c.getScope().map(s -> !cache.equals(CheckThenActRule.leaf(s))).orElse(true);
                }
            }
            for (AssignExpr a : root.findAll(AssignExpr.class)) {
                if (a.getTarget() instanceof NameExpr t && t.getNameAsString().equals(n.getNameAsString()) && a.getValue() instanceof MethodCallExpr c) {
                    return c.getScope().map(s -> !cache.equals(CheckThenActRule.leaf(s))).orElse(true);
                }
            }
        }
        return false;
    }

    /** `cache.get(k) == null`, `!cache.containsKey(k)`, or `v == null` where v was read from the cache. */
    private static String missOf(Expression cond, Map<String, String> readFrom) {
        if (cond instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                && u.getExpression() instanceof MethodCallExpr c && c.getNameAsString().equals("containsKey")) {
            return c.getScope().map(CheckThenActRule::leaf).orElse(null);
        }
        if (cond instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.EQUALS) {
            Expression other = b.getRight() instanceof NullLiteralExpr ? b.getLeft() : b.getLeft() instanceof NullLiteralExpr ? b.getRight() : null;
            if (other instanceof MethodCallExpr c && (c.getNameAsString().equals("get") || c.getNameAsString().equals("getIfPresent"))) {
                return c.getScope().map(CheckThenActRule::leaf).orElse(null);
            }
            if (other instanceof NameExpr n) {
                return readFrom.get(n.getNameAsString());
            }
        }
        return null;
    }

    private static boolean protectedBody(CallableDeclaration<?> m) {
        return !m.findAll(com.github.javaparser.ast.stmt.SynchronizedStmt.class).isEmpty()
                || m.findAll(MethodCallExpr.class).stream().anyMatch(c -> PROTECTION.contains(c.getNameAsString()));
    }

    private static Finding finding(Path file, Node at, String message) {
        return new Finding("CS001", file, at.getBegin().map(p -> p.line).orElse(0),
                "Cache stampede: " + message + ". When a popular key expires, every concurrent request misses and hits the database together.",
                "single-flight the load: computeIfAbsent, one in-flight CompletableFuture per key, or a Caffeine/Guava LoadingCache; add jitter to expiry times",
                LEARN);
    }
}
