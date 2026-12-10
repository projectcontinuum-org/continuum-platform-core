# Contributing to continuum-platform-core

Thanks for your interest in contributing to Project Continuum. This repository holds the core backend: the API server, orchestration service, worker framework and shared libraries.

By contributing, you agree that your contributions are licensed under the [Apache License 2.0](LICENSE), the same license as this project.

## Ways to contribute

- **Report a bug or request a feature** by [opening an issue](https://github.com/projectcontinuum-org/continuum-platform-core/issues). Include what you expected, what happened, and steps to reproduce. For bugs, include versions and relevant logs.
- **Improve the documentation**, including typos and unclear explanations. The docs live in [continuum-docs](https://github.com/projectcontinuum-org/continuum-docs).
- **Submit a pull request** for a bug fix or feature. For anything larger than a small fix, open an issue first so we can agree on the approach before you invest time.

## Development setup

You will need **JDK 21** ([Eclipse Temurin](https://adoptium.net/) is recommended). Docker is needed to run the local stack.

```bash
git clone https://github.com/<your-username>/continuum-platform-core.git
cd continuum-platform-core

# Build everything and run all tests
./gradlew build

# Build or test a single module
./gradlew :continuum-api-server:build
./gradlew :continuum-orchestration-service:test

# Run one test class
./gradlew :continuum-credentials-server:test --tests "org.projectcontinuum.core.credentials.service.CredentialServiceTest"

# Reformat the code (Kotlin sources and Gradle scripts); CI enforces ktlint via spotlessCheck
./gradlew spotlessApply
```

To run the full stack locally, use [continuum-local-setup](https://github.com/projectcontinuum-org/continuum-local-setup). See `AGENTS.md` for module-level notes.

## Pull request process

1. Fork the repository and create a branch from `main`.
2. Keep each pull request focused on one change.
3. Make sure the build and tests above pass locally, and add or update tests for behavior you change. Run `./gradlew spotlessApply` before pushing so `./gradlew spotlessCheck` passes, and run `./gradlew detekt` to catch code-quality issues (both are part of `./gradlew check`/`build` and CI).
4. Write a clear commit message and pull request description: a short imperative summary line (for example "Fix retry config validation"), followed by the reason for the change.
5. Open the pull request against `main` and respond to review feedback. A maintainer will merge it once it is approved and CI passes.

## Dependency updates

Renovate opens grouped dependency update PRs every Monday (settings in `renovate.json` and the org-wide preset in `projectcontinuum-org/.github`). Review them like any other PR. Minor and major updates of Spring Boot, springdoc, swagger-core, protobuf, cel-java, Detekt and Kotlin are held back until someone ticks them in the Dependency Dashboard issue, because their versions must match (see `gradle/libs.versions.toml`). A PR that adds a dependency with a high or critical known vulnerability fails the Dependency Review check.

## Other Continuum repositories

Project Continuum is split across several repositories. If your change belongs elsewhere, see the [organization overview](https://github.com/projectcontinuum-org) and the [documentation](https://docs.projectcontinuum.org).

<!-- temporary: verifies that required CI checks are skipped for docs-only pull requests -->
