package dev.toolstack.incidentlint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** VT001 (#004), RC001 (#005), CS001 (#006). */
class ConcurrencyRulesTest {

    private final IncidentLint lint = new IncidentLint();

    private List<Finding> run(String source) {
        return lint.lintSource(source, Path.of("Test.java"));
    }

    private List<String> ids(String source) {
        return run(source).stream().map(Finding::ruleId).toList();
    }

    // ---------- VT001: blocking inside synchronized ----------

    @Test
    void vt001FlagsSleepInsideSynchronizedMethod() {
        List<Finding> found = run("""
                class Client {
                    synchronized String fetch(int sku) throws InterruptedException {
                        Thread.sleep(200);
                        return "x";
                    }
                }
                """);
        assertEquals(1, found.size());
        assertEquals("VT001", found.get(0).ruleId());
        assertEquals(3, found.get(0).line());
        assertTrue(found.get(0).message().contains("Thread.sleep()"));
    }

    @Test
    void vt001FlagsHttpAndJdbcInsideSynchronizedBlock() {
        assertEquals(List.of("VT001"), ids("""
                class Repo {
                    void load() {
                        synchronized (lock) {
                            rows = statement.executeQuery("select 1");
                        }
                    }
                }
                """));
        assertEquals(List.of("VT001"), ids("""
                class Api {
                    synchronized Order get(long id) {
                        return restTemplate.getForObject("/orders/" + id, Order.class);
                    }
                }
                """));
    }

    @Test
    void vt001ReportsOncePerSynchronizedScope() {
        assertEquals(1, ids("""
                class C {
                    synchronized void m() throws Exception {
                        Thread.sleep(1);
                        Thread.sleep(2);
                    }
                }
                """).size());
    }

    @Test
    void vt001IgnoresReentrantLockAndCodeOutsideTheLock() {
        assertEquals(List.of(), ids("""
                class Client {
                    private final ReentrantLock lock = new ReentrantLock();
                    String fetch() throws InterruptedException {
                        lock.lock();
                        try {
                            Thread.sleep(200);
                        } finally {
                            lock.unlock();
                        }
                        return "x";
                    }
                    void other() throws InterruptedException {
                        synchronized (this) { counter++; }
                        Thread.sleep(5);
                    }
                }
                """));
    }

    @Test
    void vt001IgnoresBlockingCallsInsideALambdaThatRunsLater() {
        assertEquals(List.of(), ids("""
                class C {
                    synchronized void schedule() {
                        pool.submit(() -> Thread.sleep(100));
                    }
                }
                """));
    }

    // ---------- RC001: check-then-act ----------

    @Test
    void rc001FlagsTheIncident005AtomicCheckThenSet() {
        List<Finding> found = run("""
                class Store {
                    final AtomicReference<Plan> live = new AtomicReference<>();
                    void apply(Plan plan) throws InterruptedException {
                        Plan current = live.get();
                        if (current == null || plan.generation() > current.generation()) {
                            slowRetries.await();
                            live.set(plan);
                        }
                    }
                }
                """);
        assertEquals(1, found.size());
        assertEquals("RC001", found.get(0).ruleId());
        assertEquals(7, found.get(0).line());
    }

    @Test
    void rc001FlagsFieldAccessReceiversLikeDnsLive() {
        assertEquals(List.of("RC001"), ids("""
                class Enactor {
                    static class DnsStore { final AtomicReference<Plan> live = new AtomicReference<>(); }
                    static void buggyApply(DnsStore dns, Plan plan) {
                        Plan current = dns.live.get();
                        if (current == null || plan.generation() > current.generation()) {
                            dns.live.set(plan);
                        }
                    }
                }
                """));
    }

    @Test
    void rc001IgnoresCompareAndSetSynchronizedAndUnrelatedSets() {
        assertEquals(List.of(), ids("""
                class Store {
                    final AtomicReference<Plan> live = new AtomicReference<>();
                    boolean safe(Plan plan) {
                        while (true) {
                            Plan current = live.get();
                            if (current != null && plan.generation() <= current.generation()) return false;
                            if (live.compareAndSet(current, plan)) return true;
                        }
                    }
                    synchronized void locked(Plan plan) {
                        if (live.get() == null) live.set(plan);
                    }
                    void other(Plan plan) {
                        synchronized (this) {
                            if (live.get() == null) { live.set(plan); }
                        }
                        if (ready) { live.set(plan); }
                    }
                }
                """));
    }

    @Test
    void rc001FlagsConcurrentMapContainsKeyThenPut() {
        List<Finding> found = run("""
                class Registry {
                    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
                    Session open(String id) {
                        if (!sessions.containsKey(id)) {
                            sessions.put(id, new Session(id));
                        }
                        return sessions.get(id);
                    }
                    Session open2(String id) {
                        Session s = sessions.get(id);
                        if (s == null) {
                            sessions.put(id, new Session(id));
                        }
                        return sessions.get(id);
                    }
                }
                """);
        assertEquals(2, found.size());
        assertTrue(found.stream().allMatch(f -> f.ruleId().equals("RC001")));
    }

    @Test
    void rc001IgnoresPlainHashMapsAndAtomicPutIfAbsent() {
        assertEquals(List.of(), ids("""
                class Registry {
                    private final Map<String, Session> plain = new HashMap<>();
                    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
                    Session a(String id) {
                        if (!plain.containsKey(id)) { plain.put(id, new Session(id)); }
                        return plain.get(id);
                    }
                    Session b(String id) {
                        return sessions.computeIfAbsent(id, Session::new);
                    }
                }
                """));
    }

    // ---------- CS001: cache stampede ----------

    @Test
    void cs001FlagsMapCacheMissThatLoadsAndPuts() {
        List<Finding> found = run("""
                class ProductService {
                    private final Map<String, List<Product>> cache = new ConcurrentHashMap<>();
                    List<Product> top() {
                        List<Product> hit = cache.get("top");
                        if (hit == null) {
                            List<Product> fresh = repository.findTopProducts();
                            cache.put("top", fresh);
                            return fresh;
                        }
                        return hit;
                    }
                }
                """);
        assertEquals(1, found.size());
        assertEquals("CS001", found.get(0).ruleId());
        assertEquals(7, found.get(0).line());
    }

    @Test
    void cs001FlagsTheIncident006NaiveCacheField() {
        List<Finding> found = run("""
                class NaiveCache {
                    volatile String value;
                    public String get(Database db) throws Exception {
                        String hit = value;
                        if (hit != null) return hit;
                        String fresh = db.heavyTopQuery();
                        value = fresh;
                        return fresh;
                    }
                }
                """);
        assertEquals(1, found.size());
        assertEquals("CS001", found.get(0).ruleId());
        assertEquals(7, found.get(0).line());
    }

    @Test
    void cs001IgnoresSingleFlightLockedAndSynchronizedLoads() {
        assertEquals(List.of(), ids("""
                class SingleFlightCache {
                    volatile String value;
                    final ConcurrentHashMap<String, CompletableFuture<String>> inFlight = new ConcurrentHashMap<>();
                    public String get(Database db) throws Exception {
                        String hit = value;
                        if (hit != null) return hit;
                        return inFlight.computeIfAbsent("top", k -> CompletableFuture.supplyAsync(() -> { value = db.q(); return value; })).get();
                    }
                }
                class LockedCache {
                    volatile String value;
                    final ReentrantLock lock = new ReentrantLock();
                    public String get(Database db) {
                        String hit = value;
                        if (hit != null) return hit;
                        lock.lock();
                        try { value = db.heavyTopQuery(); return value; } finally { lock.unlock(); }
                    }
                }
                class SyncCache {
                    private final Map<String, String> cache = new HashMap<>();
                    synchronized String get(String k) {
                        if (cache.get(k) == null) { cache.put(k, repo.load(k)); }
                        return cache.get(k);
                    }
                }
                """));
    }

    @Test
    void cs001IgnoresMapsThatAreNotNamedLikeACacheAndCheapValues() {
        assertEquals(List.of(), ids("""
                class Index {
                    private final Map<String, Integer> counts = new HashMap<>();
                    private final Map<String, List<String>> cache = new HashMap<>();
                    void add(String k) {
                        if (counts.get(k) == null) { counts.put(k, repo.count(k)); }
                    }
                    void warm(String k) {
                        if (cache.get(k) == null) { cache.put(k, new ArrayList<>()); }
                    }
                }
                """));
    }
}
