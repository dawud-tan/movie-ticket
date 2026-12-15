# movie-ticket

This checkout contains the standalone cinema booking web app. Use the
[README](README.md) for PostgreSQL setup, booking behavior, and local development.

## Build and verify

Use JDK 25. Check `java -version` first. Run `./mvnw test` for the JVM suite
and JS checks. Most JVM tests use Testcontainers PostgreSQL. Check `docker info`
or use the rootless Podman socket described in the
[movie-ticket test setup](README.md#tests).

Without a container runtime, run this container-free subset and report the coverage gap.

```bash
./mvnw test -Dtest=Code128Test,LanguageTest,SlugTest,SeatMapCsvTest,TimestampAuthorityTest
```

For a JVM package, run `./mvnw package -DskipTests`. The runnable entry point is
`target/quarkus-app/quarkus-run.jar`. Skipping tests also skips the JS checks and
Node download.

The `native` profile builds `target/booking-platform-1.0.0-SNAPSHOT-runner`.
Verify native-sensitive changes, including dependency or native metadata changes,
with the JDK 25 Mandrel container and the native integration tests.

```bash
./mvnw verify -Dnative \
  -Dquarkus.native.container-build=true \
  -Dquarkus.native.builder-image=quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25
```

Use the [Codex test runner](.codex/agents/test-runner.toml) for verification.
Run resource-intensive checks one at a time and report fresh JVM, JS, and applicable
native results. Include the failing test and its assertion or error.

## Graphify

Use the [repository Graphify skill](.agents/skills/graphify/SKILL.md) for `/graphify`.
When `graphify-out/graph.json` exists, run `graphify query "<question>"` before
searching or reading source for a codebase question. Use `graphify path` or
`graphify explain` for specific relationships and symbols. Build or refresh the
code graph with `GRAPHIFY_NO_BACKUP=1 graphify update .` after code changes.
Use the skill's update workflow to index documentation. Keep `graphify-out/` local.
