package dev.toolstack.incidentlint.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import dev.toolstack.incidentlint.Finding;
import dev.toolstack.incidentlint.Rule;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>RC001</b> Check-then-act on shared state, where the check can be stale by the time the write happens:
 * <ul>
 *   <li>an {@code Atomic*} value is read ({@code get()}), tested in an {@code if}, then blindly {@code set()};</li>
 *   <li>a {@code ConcurrentMap} is tested ({@code containsKey}, {@code get() == null}) then {@code put()}.</li>
 * </ul>
 * Incident #005: a slow worker checked "is my plan newer?" once, waited, then overwrote a newer plan. The lint
 * only sees one file at a time and does not detect cleanup code that deletes live state: review that by hand.
 */
public final class CheckThenActRule implements Rule {

    private static final String LEARN = "https://github.com/toolstackdev/production-incident-room/tree/main/005-check-then-act-race";
    private static final Set<String> ATOMICS = Set.of("AtomicReference", "AtomicInteger", "AtomicLong", "AtomicBoolean");
    private static final Set<String> CONCURRENT_MAPS = Set.of("ConcurrentHashMap", "ConcurrentMap", "ConcurrentSkipListMap");
    private static final Set<String> ATOMIC_UPDATES = Set.of("compareAndSet", "weakCompareAndSet", "updateAndGet",
            "getAndUpdate", "accumulateAndGet", "getAndAccumulate", "compareAndExchange");

    @Override
    public String id() {
        return "RC";
    }

    @Override
    public List<Finding> check(CompilationUnit unit, Path file) {
        Set<String> atomics = new HashSet<>();
        Set<String> maps = new HashSet<>();
        for (VariableDeclarator v : unit.findAll(VariableDeclarator.class)) {
            collect(v.getType(), v.getNameAsString(), atomics, maps);
        }
        for (Parameter p : unit.findAll(Parameter.class)) {
            collect(p.getType(), p.getNameAsString(), atomics, maps);
        }
        List<Finding> out = new ArrayList<>();
        if (atomics.isEmpty() && maps.isEmpty()) {
            return out;
        }
        for (CallableDeclaration<?> m : unit.findAll(CallableDeclaration.class)) {
            if (m instanceof MethodDeclaration md && md.isSynchronized()) {
                continue;
            }
            Map<String, String> readFrom = readsOf(m);   // local variable -> the atomic/map it was read from
            for (IfStmt ifs : m.findAll(IfStmt.class)) {
                if (insideSynchronized(ifs)) {
                    continue;
                }
                checkAtomics(m, ifs, atomics, readFrom, file, out);
                checkMaps(ifs, maps, readFrom, file, out);
            }
        }
        // nested ifs see the same write: keep one finding per line
        Set<Integer> lines = new HashSet<>();
        out.removeIf(f -> !lines.add(f.line()));
        return out;
    }

    private static void collect(com.github.javaparser.ast.type.Type type, String name, Set<String> atomics, Set<String> maps) {
        if (type instanceof ClassOrInterfaceType t) {
            if (ATOMICS.contains(t.getNameAsString())) {
                atomics.add(name);
            } else if (CONCURRENT_MAPS.contains(t.getNameAsString())) {
                maps.add(name);
            }
        }
    }

    /** `T v = X.get()` / `X.get(k)` / `X.getIfPresent(k)`: remembers that v came from X. */
    private static Map<String, String> readsOf(CallableDeclaration<?> m) {
        Map<String, String> out = new HashMap<>();
        for (VariableDeclarator v : m.findAll(VariableDeclarator.class)) {
            v.getInitializer().ifPresent(init -> {
                if (init instanceof MethodCallExpr c && c.getNameAsString().startsWith("get") && c.getScope().isPresent()) {
                    String s = leaf(c.getScope().get());
                    if (s != null) {
                        out.put(v.getNameAsString(), s);
                    }
                }
            });
        }
        return out;
    }

    private void checkAtomics(CallableDeclaration<?> m, IfStmt ifs, Set<String> atomics, Map<String, String> readFrom,
                              Path file, List<Finding> out) {
        for (MethodCallExpr set : ifs.getThenStmt().findAll(MethodCallExpr.class)) {
            checkSet(m, ifs, set, atomics, readFrom, file, out);
        }
        ifs.getElseStmt().ifPresent(e -> e.findAll(MethodCallExpr.class).forEach(set -> checkSet(m, ifs, set, atomics, readFrom, file, out)));
    }

    private void checkSet(CallableDeclaration<?> m, IfStmt ifs, MethodCallExpr set, Set<String> atomics,
                          Map<String, String> readFrom, Path file, List<Finding> out) {
        if (!set.getNameAsString().equals("set") || set.getScope().isEmpty() || insideSynchronized(set)) {
            return;
        }
        String x = leaf(set.getScope().get());
        if (x == null || !atomics.contains(x) || !conditionReads(ifs.getCondition(), x, readFrom) || usesAtomicUpdate(m, x)) {
            return;
        }
        out.add(new Finding("RC001", file, set.getBegin().map(p -> p.line).orElse(0),
                "%s.set() runs after an earlier check of %s.get(). Another thread can change %s in between, so this write can overwrite a newer value with a stale one."
                        .formatted(x, x, x),
                "re-check at write time with compareAndSet(expected, new) in a loop, or use updateAndGet/accumulateAndGet",
                LEARN));
    }

    private void checkMaps(IfStmt ifs, Set<String> maps, Map<String, String> readFrom, Path file, List<Finding> out) {
        String x = absenceCheckOf(ifs.getCondition(), maps, readFrom);
        if (x == null) {
            return;
        }
        for (MethodCallExpr put : ifs.getThenStmt().findAll(MethodCallExpr.class)) {
            if (put.getNameAsString().equals("put") && put.getScope().map(s -> x.equals(leaf(s))).orElse(false)
                    && !insideSynchronized(put)) {
                out.add(new Finding("RC001", file, put.getBegin().map(p -> p.line).orElse(0),
                        "check-then-act on a ConcurrentMap: %s is tested for a missing key, then put() runs. Another thread can insert the key in between, and this put() overwrites its value."
                                .formatted(x),
                        "use putIfAbsent(key, value) or computeIfAbsent(key, k -> ...): the check and the write must be one atomic call",
                        LEARN));
                return;
            }
        }
    }

    /** `!X.containsKey(k)`, `X.get(k) == null`, or `v == null` where v = X.get(k). Returns X or null. */
    private static String absenceCheckOf(Expression cond, Set<String> maps, Map<String, String> readFrom) {
        if (cond instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                && u.getExpression() instanceof MethodCallExpr c && c.getNameAsString().equals("containsKey")) {
            return c.getScope().map(CheckThenActRule::leaf).filter(maps::contains).orElse(null);
        }
        if (cond instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.EQUALS) {
            Expression other = b.getRight() instanceof NullLiteralExpr ? b.getLeft() : b.getLeft() instanceof NullLiteralExpr ? b.getRight() : null;
            if (other instanceof MethodCallExpr c && c.getNameAsString().equals("get")) {
                return c.getScope().map(CheckThenActRule::leaf).filter(maps::contains).orElse(null);
            }
            if (other instanceof NameExpr n) {
                String from = readFrom.get(n.getNameAsString());
                return from != null && maps.contains(from) ? from : null;
            }
        }
        return null;
    }

    /** Does the condition read X directly (X.get()) or through a local that was read from X? */
    private static boolean conditionReads(Expression cond, String x, Map<String, String> readFrom) {
        for (MethodCallExpr c : cond.findAll(MethodCallExpr.class)) {
            if (c.getNameAsString().equals("get") && c.getScope().map(s -> x.equals(leaf(s))).orElse(false)) {
                return true;
            }
        }
        for (NameExpr n : cond.findAll(NameExpr.class)) {
            if (x.equals(readFrom.get(n.getNameAsString()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesAtomicUpdate(CallableDeclaration<?> m, String x) {
        return m.findAll(MethodCallExpr.class).stream().anyMatch(c -> ATOMIC_UPDATES.contains(c.getNameAsString())
                && c.getScope().map(s -> x.equals(leaf(s))).orElse(false));
    }

    private static boolean insideSynchronized(Node n) {
        Node p = n.getParentNode().orElse(null);
        while (p != null) {
            if (p instanceof SynchronizedStmt || (p instanceof MethodDeclaration md && md.isSynchronized())) {
                return true;
            }
            p = p.getParentNode().orElse(null);
        }
        return false;
    }

    /** The last name of a receiver: `live`, `this.live` and `dns.live` all give "live". */
    static String leaf(Expression e) {
        if (e instanceof NameExpr n) {
            return n.getNameAsString();
        }
        if (e instanceof FieldAccessExpr f) {
            return f.getNameAsString();
        }
        return null;
    }
}
