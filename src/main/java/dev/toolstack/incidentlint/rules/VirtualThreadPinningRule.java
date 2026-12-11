package dev.toolstack.incidentlint.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import dev.toolstack.incidentlint.Finding;
import dev.toolstack.incidentlint.Rule;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * <b>VT001</b> A blocking call (sleep, HTTP, JDBC, file I/O, a blocking queue, Future.get) inside a
 * {@code synchronized} method or block. On Java 21-23 a virtual thread that blocks while holding a monitor
 * pins its carrier thread; enough of them and the whole carrier pool is stuck.
 *
 * Incident #004: one slow downstream call froze every request, with the CPU idle. Java 24 (JEP 491) removes
 * this pinning, but most production fleets are still on 21.
 */
public final class VirtualThreadPinningRule implements Rule {

    private static final String LEARN = "https://github.com/toolstackdev/production-incident-room/tree/main/004-virtual-thread-pinning";

    @Override
    public String id() {
        return "VT";
    }

    @Override
    public List<Finding> check(CompilationUnit unit, Path file) {
        List<Finding> out = new ArrayList<>();
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodDeclaration m : unit.findAll(MethodDeclaration.class)) {
            if (m.isSynchronized() && m.getBody().isPresent()) {
                scan(m.getBody().get(), "synchronized method " + m.getNameAsString() + "()", file, out, reported);
            }
        }
        for (SynchronizedStmt s : unit.findAll(SynchronizedStmt.class)) {
            scan(s.getBody(), "synchronized block", file, out, reported);
        }
        return out;
    }

    private static void scan(BlockStmt body, String where, Path file, List<Finding> out, Set<Node> reported) {
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (reported.contains(call) || deferred(call, body)) {
                continue;
            }
            String what = blocking(call);
            if (what == null) {
                continue;
            }
            reported.add(call);
            out.add(new Finding("VT001", file, call.getBegin().map(p -> p.line).orElse(0),
                    "%s inside a %s blocks while holding the monitor. A virtual thread that blocks here pins its carrier thread on Java 21-23 (fixed in Java 24): under load the carrier pool runs out and the app freezes with an idle CPU."
                            .formatted(what, where),
                    "replace synchronized with a ReentrantLock (lock(); try { ... } finally { unlock(); }), or move the blocking call outside the lock",
                    LEARN));
            return; // one finding per synchronized scope is enough
        }
    }

    /** A call inside a lambda or anonymous class runs later, not while the monitor is held. */
    private static boolean deferred(MethodCallExpr call, BlockStmt scope) {
        Node n = call.getParentNode().orElse(null);
        while (n != null && n != scope) {
            if (n instanceof LambdaExpr || n instanceof ObjectCreationExpr || n instanceof ClassOrInterfaceDeclaration) {
                return true;
            }
            n = n.getParentNode().orElse(null);
        }
        return false;
    }

    /** What kind of blocking call this is, or null. Name-based, so it only matches shapes that are rarely anything else. */
    static String blocking(MethodCallExpr c) {
        String name = c.getNameAsString();
        String scope = c.getScope().map(Node::toString).orElse("");
        String lower = scope.toLowerCase(Locale.ROOT);
        int args = c.getArguments().size();
        if (name.equals("sleep") && (scope.equals("Thread") || scope.startsWith("TimeUnit"))) {
            return "Thread.sleep()";
        }
        if (Set.of("executeQuery", "executeUpdate", "executeBatch").contains(name)) {
            return "a JDBC call (" + name + ")";
        }
        if (Set.of("getForObject", "getForEntity", "postForObject", "postForEntity", "postForLocation").contains(name)) {
            return "an HTTP call (" + name + ")";
        }
        if (name.equals("exchange") && (lower.contains("rest") || lower.contains("template") || lower.contains("client"))) {
            return "an HTTP call (exchange)";
        }
        if (name.equals("send") && args == 2 && (lower.contains("http") || lower.contains("client"))) {
            return "an HTTP call (send)";
        }
        if (scope.equals("Files") && (name.startsWith("read") || name.startsWith("write") || name.startsWith("copy")
                || name.equals("list") || name.equals("walk"))) {
            return "file I/O (Files." + name + ")";
        }
        if ((name.equals("take") || name.equals("put")) && lower.contains("queue")) {
            return "a blocking queue " + name + "()";
        }
        if ((name.equals("get") || name.equals("join")) && args == 0 && lower.contains("future")) {
            return "waiting on a Future (" + name + ")";
        }
        if (name.equals("acquire") && lower.contains("semaphore")) {
            return "Semaphore.acquire()";
        }
        return null;
    }
}
