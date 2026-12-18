# suspendo-detekt

Static detekt rules for Suspendo workflows (`io.github.suspendo-dev:suspendo-detekt`).

## Why (D14)

Suspendo replays a workflow body from the top after a crash while skipping completed `step { ... }` blocks from the journal, so wall-clock reads, randomness, real-time sleeps, or unjournaled I/O outside `step { ... }` can return different values on replay and silently diverge control flow. Per design decision D14, Suspendo rejects KSP codegen, Kotlin IR compiler plugins, and runtime sandboxing in order to keep workflows plain `suspend` functions with zero runtime overhead. This module delivers D14 Tier 1 — an opt-in static detekt rule (compatible with detekt `1.23.x`) that flags common non-deterministic calls inside `workflow { ... }` lambdas outside `step { ... }` blocks at build time and points callers to `step { }`, `WorkflowContext.clock`, or `WorkflowContext.delayUntil`.

## What it guards

Rule set id: `suspendo`
Rules: `NonDeterministicCallInWorkflow`, `BlockingCallInWorkflow`, and `PrintlnInWorkflow` (all active by default)

Inside any lambda passed to `workflow` (such as `Suspendo.workflow(id, journal) { ... }`), calls **outside** a nested `step { ... }` block are flagged for:

- **System clocks**: `System.currentTimeMillis()`, `System.nanoTime()`
- **`java.time` wall clocks**: `Instant.now()`, `LocalDateTime.now()`, `LocalDate.now()`, `LocalTime.now()`, `ZonedDateTime.now()`, `OffsetDateTime.now()`, `OffsetTime.now()`, `Clock.system*()` (`system`, `systemUTC`, `systemDefaultZone`), and `Clock.System.now()`
- **Legacy wall clock**: `java.util.Date()`
- **Randomness**: `kotlin.random.Random` / `Random.Default` (`nextInt`, `nextLong`, `nextDouble`, `nextFloat`, `nextBoolean`, `nextBytes`, `nextBits`, `nextUInt`, `nextULong`, `nextUBytes`), imported `kotlin.random.next*`, `java.util.Random()`, `SecureRandom()`, `ThreadLocalRandom.current()`, `Math.random()`
- **Random UUID**: `java.util.UUID.randomUUID()`
- **Real-time coroutine sleep**: `kotlinx.coroutines.delay(...)` (message points to durable `WorkflowContext.delayUntil`)
- **File I/O (`java.io` / `java.nio`)**: `Files.*` read/write/filesystem operations, `FileChannel.open` / `AsynchronousFileChannel.open`, `FileInputStream` / `FileOutputStream` / `FileReader` / `FileWriter` / `RandomAccessFile`, and `File` / `Path` read/write helpers (`readText`, `readBytes`, `readLines`, `forEachLine`, `useLines`, `inputStream`, `bufferedReader`, `reader`, `writeText`, `writeBytes`, `appendText`, `appendBytes`, `outputStream`, `bufferedWriter`, `listFiles`)
- **Network I/O (`java.net` / `java.net.http`)**: `Socket` / `ServerSocket` / `DatagramSocket`, `SocketChannel.open` / `ServerSocketChannel.open` / `DatagramChannel.open`, `InetAddress.getByName` / `getAllByName` / `getLocalHost`, `URL.openStream` / `openConnection` / `readText` / `readBytes`, and `HttpClient.send` / `sendAsync`

Calls inside `step { ... }`, calls outside `workflow { ... }`, non-matching function names (e.g. `workflowContext { ... }`), deterministic calls (`UUID.fromString`, `Clock.fixed`, seeded `Random(seed)`), and Suspendo's durable APIs (`clock.now()`, `delayUntil(...)`) are not flagged. Because analysis is purely syntactic (PSI without a compiler plugin), it is heuristic and cannot see through arbitrary helper functions called from a workflow body.

### Stdout writes (M20)

The third rule, `PrintlnInWorkflow`, flags stdout writes in the same scope (inside `workflow { ... }` outside `step { ... }`):

- **stdout writes**: unqualified `println(...)` / `print(...)` — bare, `kotlin.io`-qualified, explicitly imported, or import-aliased from `kotlin.io` — plus `System.out.print` / `println` / `printf` / `format` and any `System.err.*` call

A workflow body replays from the top after every crash, so a stdout write outside `step { ... }` duplicates its output on each replay and misleads operators watching the logs; the identical call inside `step { ... }` runs once per commit and is legitimate. The message points to the remediation: move into `step { }` or log outside the workflow. Unlike detekt's file-wide `Println` style rule, this rule is workflow-scoped and replay-motivated; it never overlaps `NonDeterministicCallInWorkflow` (the `IoAndNetworkMatcher` method sets contain no `println` / `print` / `System.out` / `System.err`, and its file-IO matchers require File/Path receivers). Files that redefine `println` / `print` locally or import a conflicting `println` are not flagged for the bare call (the name resolves to the user's declaration), while `kotlin.io.println(...)`-qualified calls stay flagged.

### Blocking calls

Rule: `BlockingCallInWorkflow` (active by default)

The same body is additionally scanned for **blocking calls** — calls that park a workflow worker thread (a bounded pool shared by every workflow on the host) and whose effect re-executes when the body replays after a crash. Inside a `workflow { ... }` lambda, calls **outside** a nested `step { ... }` block are flagged for:

- **`runBlocking`**: `kotlinx.coroutines.runBlocking(...)` unqualified, fully qualified (`kotlinx.coroutines.runBlocking`), or via an import alias — the message points to `launch`/`async` or moving the work into `step { }`
- **Thread sleeps**: `Thread.sleep(...)`, `Thread.currentThread().sleep(...)`, and `TimeUnit.SECONDS.sleep(...)` (any of the seven `TimeUnit` constants, including FQN and import alias of `TimeUnit`)
- **Thread joins**: `threadObj.join(...)` where the receiver resolves to `Thread` (`Thread`, `java.lang.Thread`, an import alias, or a `Thread.currentThread()` chain) or its last name segment mentions a thread (`thread.join()`, `workerThread.join()`)
- **Monitor waits**: `wait(...)` with 0–2 arguments on any receiver (the `Object.wait()` overload shapes)

Calls inside `step { ... }`, calls outside `workflow { ... }`, and suspend calls that merely await without parking the worker (such as `Job.join()`) are not flagged. Like the Tier-1 rule, analysis is purely syntactic and heuristic: a short variable name (`t`) cannot be told apart from an unrelated type, so `join` matches only Thread-typed receiver text or thread-named receivers.

## Consumer setup

Add the plugin to the `detektPlugins` configuration in your `build.gradle.kts`. Detekt discovers `SuspendoRuleSetProvider` automatically via `META-INF/services/io.gitlab.arturbosch.detekt.api.RuleSetProvider` and merges the bundled `config/config.yml` (active by default when `buildUponDefaultConfig = true`). `detekt-api` is declared `compileOnly`, so the plugin uses your project's detekt runtime without leaking conflicting dependencies.

```kotlin
plugins {
    id("io.gitlab.arturbosch.detekt") version "1.23.8"
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("config/detekt/detekt.yml"))
}

dependencies {
    detektPlugins("io.github.suspendo-dev:suspendo-detekt:<version>")
}
```

### Optional configuration (`detekt.yml`)

The rules run out of the box with no extra YAML. To tune or suppress specific calls (matching either the full call identifier or a dot-delimited suffix such as `delay` or `System.currentTimeMillis`):

```yaml
suspendo:
  active: true
  NonDeterministicCallInWorkflow:
    active: true
    ignoredCalls:
      - System.currentTimeMillis
      - kotlinx.coroutines.delay
  BlockingCallInWorkflow:
    active: true
    ignoredCalls:
      - java.lang.Thread.sleep
      - runBlocking
  PrintlnInWorkflow:
    active: true
    ignoredCalls: []
    flagsSystemStreams: true
```

For one-off escape hatches, standard `@Suppress("NonDeterministicCallInWorkflow")`, `@Suppress("BlockingCallInWorkflow")`, and `@Suppress("PrintlnInWorkflow")` work at call, function, or file scope.

`PrintlnInWorkflow` additionally supports `flagsSystemStreams` (default `true`). Setting it to `false` keeps `System.out` / `System.err` calls legal — for codebases that deliberately print to the streams — while unqualified `println` / `print` stay flagged.
