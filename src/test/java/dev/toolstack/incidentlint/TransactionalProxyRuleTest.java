package dev.toolstack.incidentlint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class TransactionalProxyRuleTest {

    private final IncidentLint lint = new IncidentLint();

    private List<String> ids(String source) {
        return lint.lintSource(source, Path.of("Test.java")).stream().map(Finding::ruleId).toList();
    }

    @Test
    void flagsTheIncident003SelfCall() {
        List<Finding> found = lint.lintSource("""
                @Service
                public class OrderService {
                    public void refund(Order order) {
                        processRefund(order);
                    }
                    @Transactional
                    public void processRefund(Order order) {
                        ledger.debit(order);
                        orders.markRefunded(order);
                    }
                }
                """, Path.of("OrderService.java"));
        assertEquals(1, found.size());
        assertEquals("TX001", found.get(0).ruleId());
        assertEquals(4, found.get(0).line());
        assertTrue(found.get(0).message().contains("refund() calls @Transactional processRefund()"));
    }

    @Test
    void flagsExplicitThisCall() {
        assertEquals(List.of("TX001"), ids("""
                class A {
                    void a() { this.b(); }
                    @org.springframework.transaction.annotation.Transactional void b() {}
                }
                """));
    }

    @Test
    void callThroughAnotherBeanIsFine() {
        assertEquals(List.of(), ids("""
                class OrderService {
                    private final RefundProcessor refunds;
                    void refund(Order o) { refunds.process(o); }
                }
                class RefundProcessor {
                    @Transactional void process(Order o) {}
                }
                """));
    }

    @Test
    void callerAlreadyTransactionalIsFine() {
        assertEquals(List.of(), ids("""
                class A {
                    @Transactional void a() { b(); }
                    @Transactional void b() {}
                }
                """));
        assertEquals(List.of(), ids("""
                @Transactional
                class A {
                    void a() { b(); }
                    void b() {}
                }
                """));
    }

    @Test
    void requiresNewOnSelfCallIsFlaggedEvenInsideATransaction() {
        List<Finding> found = lint.lintSource("""
                class AuditService {
                    @Transactional void save() { writeAudit(); }
                    @Transactional(propagation = Propagation.REQUIRES_NEW) void writeAudit() {}
                }
                """, Path.of("AuditService.java"));
        assertEquals(1, found.size());
        assertTrue(found.get(0).message().contains("REQUIRES_NEW is ignored"));
    }

    @Test
    void differentOverloadIsNotConfused() {
        assertEquals(List.of(), ids("""
                class A {
                    void a() { b(); }
                    void b() {}
                    @Transactional void b(int x) {}
                }
                """));
    }

    @Test
    void anonymousClassThisIsNotTheBean() {
        assertEquals(List.of(), ids("""
                class A {
                    void a() {
                        new Runnable() { public void run() { b(); } void b() {} }.run();
                    }
                    @Transactional void b() {}
                }
                """));
    }

    @Test
    void lambdaInsideTheBeanStillSkipsTheProxy() {
        assertEquals(List.of("TX001"), ids("""
                class A {
                    void a(List<Order> orders) { orders.forEach(o -> b()); }
                    @Transactional void b() {}
                }
                """));
    }

    @Test
    void flagsUnproxyableTransactionalMethods() {
        assertEquals(List.of("TX002", "TX002", "TX002"), ids("""
                class A {
                    @Transactional private void p() {}
                    @Transactional static void s() {}
                    @Transactional public final void f() {}
                    @Transactional public void ok() {}
                }
                """));
    }
}
