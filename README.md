# Incident Lint

**Catches the production bugs from *Production Incident Room* before they ship.**

Each rule matches a real incident from the ToolStack channel, so every finding links to the story, a runnable repro and the fix.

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
| *coming* | Blocking I/O inside `synchronized` on virtual threads (pinning) | #004 |
| *coming* | Check-then-act writes and cleanup that deletes live state | #005 |
| *coming* | Cache lookups with no stampede protection | #006 |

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
