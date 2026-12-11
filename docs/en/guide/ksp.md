---
description: Generate Vaxel definitions, handler calls, and native image metadata with KSP
---

# KSP code generation

Apply `vaxcer-ksp` to generate Vaxel registration and handler invocation code at compile time. It also generates reflection metadata for native images.

| Generated output | Purpose |
|---|---|
| Vaxel definitions | Register Vaxels. When the generated code can call a constructor directly, it creates the Vaxel without reflection |
| Handler calls | Call handler functions directly without going through `Method.invoke` |
| Native image metadata | Supplies reflection metadata for a [native image build](./native-image) |

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.google.devtools.ksp") version "2.3.15"
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation("io.github.vaxcer:vaxcer:1.4.0-SNAPSHOT")
    ksp("io.github.vaxcer:vaxcer-ksp:1.4.0-SNAPSHOT")
}
```

Add the Gradle configuration and start the application. You can keep your existing application code. The example log shows 12 Vaxel definitions loaded and all eight handlers using generated calls.

```text
Using 12 generated Vaxel definitions; skipping classpath scanning
Registered 8 handlers, 8 with generated invokers
```

## Rules

- Vaxel registration conditions, `@Value`, configuration binding, and dependency selection follow the same rules with generated code and reflection.
- Apply KSP to each module that contains components. If vaxcer finds generated Vaxel definitions in the scanned packages, it skips classpath scanning.
- If KSP cannot generate a direct constructor or handler call, it reports the reason in the build log. vaxcer uses reflection for that Vaxel or handler.
  - vaxcer uses reflection for a `private` constructor, a constructor with default parameters or a `vararg` parameter, or a class with several constructors and no primary constructor.
  - If a constructor or `@Vaxel` factory method injects a dependency such as `Store<String>` or `List<Store<String>>`, vaxcer registers that component through reflection. Use `@Qualifier` to select among candidates that share the same raw type.
  - vaxcer invokes a handler through reflection if it is `private`, uses a type variable or `vararg`, or has four or more parameters with default values.

## vaxcer.di.mode

| Value | Behavior |
|---|---|
| `auto` (default) | Use generated definitions when available. Otherwise, scan the classpath |
| `generated` | Use only generated definitions. Startup fails if none are available |
| `reflection` | Scan the classpath and register Vaxels through reflection. Use this mode to compare behavior with generated code |

## Options

Generated class names include the package name and a hash by default. Set the `vaxcer.module` option to supply a module identifier.

```kotlin
ksp { arg("vaxcer.module", "orders") }
```
