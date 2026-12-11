# Incident Lint

**Catches the production bugs from *Production Incident Room* before they ship.**

Each rule matches a real incident from the ToolStack channel, so every finding links to the story, a runnable repro and the fix.

**Watch the incidents:** [YouTube](https://www.youtube.com/@toolstackguide) · [Facebook](https://www.facebook.com/toolstackguide)


> 📬 **Free PDF: 10 production incident questions senior backend interviews ask**, with answers, plus one real incident every Friday. [Get it here](https://toolstack-2.kit.com/c4a393f050?utm_source=github&utm_medium=readme&utm_campaign=incident-lint)

```text
$ java -jar incident-lint.jar src/main/java
src/main/java/dev/toolstack/refund/BuggyOrderService.java:18  [TX001]
    refund() calls @Transactional processRefund() on `this`, which skips the Spring proxy: no transaction is started, so nothing will roll back if it fails.
    fix: move processRefund() into its own bean and call it through that bean, or put @Transactional on refund()
    learn: https://github.com/toolstackdev/production-incident-room/tree/main/003-transactional-self-call
incident-lint: 1 finding(s)
```

## Rules

| Rule | Catches | Incident |
|---|---|---|
| **TX001** | A method calls a `@Transactional` method on `this`, skipping the Spring proxy. No transaction starts, or `REQUIRES_NEW` is silently ignored. | #003 |
| **TX002** | `@Transactional` on a `private`, `static` or `final` method, which the proxy can't intercept. | #003 |
| **VT001** | A blocking call (sleep, HTTP, JDBC, file I/O, blocking queue, `Future.get`) inside a `synchronized` method or block. On Java 21-23 a blocked virtual thread pins its carrier thread, and enough of them freeze the app. Java 24 removes the pinning. | #004 |
| **RC001** | Check-then-act on shared state: an `Atomic*` value is read, tested, then blindly `set()`; or a `ConcurrentMap` is checked with `containsKey` / `get() == null`, then `put()`. | #005 |
| **CS001** | A cache miss that loads from a slow source and stores the result with no single-flight, lock or `computeIfAbsent`: every concurrent request runs the load when a popular key expires. | #006 |

Limits: RC001 does not detect cleanup code that deletes live state (the other half of #005): review that by hand. CS001 only looks at maps and classes whose name contains "cache". All rules read one file at a time and report only shapes they can be confident about; the new rules were tested against the incident repros and 74 files of real code, not yet on the large projects below.

## Run it

Requires Java 21+.

```bash
java -jar incident-lint.jar            # scan the current directory
java -jar incident-lint.jar src/main/java other-module/src
```

Exit code: `0` = clean, `1` = findings (fails your CI build), `2` = error.

Build from source with Maven 3.9+: `mvn package`, which produces `target/incident-lint-0.1.0.jar`.

## Tested on real code

| Project | Java files | Findings |
|---|---|---|
| spring-petclinic | 50 | 0 |
| mall | 524 | 0 |
| JeecgBoot | 778 | 2, both real `@Transactional` self-calls |
| halo | 1,443 | 0 |

Speed: about 1.5 s for 64 files on a laptop CPU.

## How it works

Incident Lint parses your source with [JavaParser](https://github.com/javaparser/javaparser). It doesn't compile or run your code, so it is fast and needs no build setup. Because it reads one file at a time, it can't see calls across classes, and it reports only patterns it can be confident about.

## Licence

MIT. Built by ToolStack: real production bugs, found and fixed in 30 seconds.
