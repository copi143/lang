# Lumos Project Goals Document

## 1. Project Positioning

Lumos is an experimental compiled native programming language targeting system services. Drawing from Kotlin's aesthetic and expressive style, it aims to keep syntax clean and appealing while addressing practical pain points commonly encountered in C++, Go, and Rust.

## 2. Primary Goals

1. **Compiler-Proxied Adaptive Memory Management**

   - Outside foreign-language interoperability boundaries, the compiler manages all memory on the programmer's behalf.
   - Instead of fixing a single memory management strategy in the language specification or delegating all allocations to a garbage collector (GC), the compiler performs detailed static analysis and proofs.
   - By selecting the best strategy for each allocation requirement, generated programs aim to outperform "naive implementations" in other languages.

2. **Heuristic Formal Verification**

   - For every verification target, the compiler outputs a definitive tri-state result: **proven correct**, **proven erroneous**, or **undecidable**.
   - It uses heuristics to accelerate proofs and adopts a best-effort approach for large codebases.
   - When encountering obstacles such as state-space explosion, the compiler should identify a reasonable path and prompt the programmer to handle it manually (by rewriting the code or supplying a proof).

## 3. Secondary Goals

- **Avoid Confusion with Other Languages**: A beginner reading a piece of code should either understand it or clearly recognize that they do not understand it—never infer an incorrect meaning based on prior experience with other languages.
- **Concise Syntax**: Assign shorter syntax to more frequently used semantics so that any code structure appearing often in real-world projects remains brief.
- **Side-Effect Classification and Management**: Explicitly classify and manage side effects across programs.
- **High Performance**: Deliver strong runtime performance alongside fast program startup.

### 4. Non-Goals and Boundaries

- **No Source Compatibility with Existing Languages**: Lumos will not maintain source-level compatibility with any existing language; it adopts fitting stylistic ideas while discarding unsuitable parts.
- **No Early Version Compatibility**: No cross-version compatibility is guaranteed during development; compatibility guarantees begin with `v0.1.0`.
- **Optional Formal Verification**: Formal verification is always optional, configured per project via build options according to project needs.
- **No Scripting Scenarios for Now**: Scripting use cases are currently out of scope.
- **Slower Compile Times Are Acceptable**: Longer compilation times are acceptable in exchange for deep analysis and optimization, provided runtime performance and startup speed remain fast.

### 5. Technical Direction and Interoperability

- **Target Platforms (Tentative)**: `amd64`, `ia32`, and `arm64`.
- **Compiler Backend**: LLVM.
- **C ABI Interoperability**: Provide type compatibility only within a reasonable scope; most Lumos types will not be directly compatible with C.

### 6. `v0.1.0` Success Criteria

- **Memory Management Hypothesis Validated**: Across representative system-service benchmarks (such as protocol parsing, in-memory indexing/caching, and concurrent message processing), non-FFI code requires no manual memory management, the compiler selects allocation strategies automatically, and the resulting native binaries consistently outperform "naive implementations" in other languages while maintaining fast startup.
- **Usable Heuristic Verification**: When enabled via a build flag, the verifier reliably produces tri-state results, runs predictably on medium-sized codebases, and provides clear, actionable guidance for rewriting code or supplying proofs when facing state-space explosion.
- **Syntax and Readability Validated**: A complete small system service is built in Lumos and reviewed by developers with Kotlin, C++, Go, and Rust backgrounds, confirming that common constructs stay concise and do not cause cross-language misreading.
- **Stability for Compatibility Guarantees**: Core syntax, side-effect categories, interoperability boundaries, and verification configuration are stable enough to honestly commit to cross-version compatibility starting from `v0.1.0`.
