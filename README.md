# Tracemap — Endpoint & Data Lineage Explorer

A local-first web application that statically scans Java / Spring Boot microservice repositories and visualizes, for every endpoint, scheduled job, or message listener, what it calls: internal methods, other microservices, database tables (read/write), caches, and message topics.

Built for L3 support, impact analysis, and developer onboarding — **100% offline, read-only on your repositories, and zero external database servers required.**

---

## Features

- **Two-Phase Static Analysis**:
  - **Phase A (Per-File Facts)**: Parses `.java`, MyBatis `.xml`, and `application*.yml|properties` into deterministic JSON facts cached in SQLite by SHA-256 file hash.
  - **Phase B (Global Resolution)**: Resolves Spring bean wiring (`@Service`, `@Repository`, `@Qualifier`, `@Primary`, `@RequiredArgsConstructor`), meta-annotations, inherited `@RequestMapping`s, value templates (`@Value`, constants, config properties), wrapper inference, and cross-repo HTTP links.
- **Supported Spring Boot Patterns**:
  - **Entrypoints**: `@RestController`, `@Controller`, `@RequestMapping` / `@GetMapping` / `@PostMapping` / `@PutMapping` / `@DeleteMapping` / `@PatchMapping`, custom meta-annotations, `@Scheduled`, `@KafkaListener`, `@RabbitListener`.
  - **HTTP Clients**: `RestTemplate`, `WebClient` / `RestClient` fluent chains, `@FeignClient`, plus custom YAML-configured wrappers.
  - **Persistence**: Spring Data `JpaRepository` (`@Entity` / `@Table` / `@Query`), `JdbcTemplate` / `NamedParameterJdbcTemplate`, MyBatis XML mappers.
  - **Messaging & Cache**: `KafkaTemplate`, `RabbitTemplate`, `@Cacheable`.
- **Cross-Service & Reverse Lineage**:
  - Double-click any linked `HTTP CALL` node to jump directly into the target service's endpoint lineage.
  - Toggle **Upstream (Who uses?)** on any database table, topic, or endpoint for instant impact analysis.
- **Honest Uncertainty & Custom Rules**:
  - Edges carry confidence levels (`certain`, `high`, `ambiguous`, `partial`, `unresolved`).
  - Unresolved call sites are grouped in the **Coverage** view with a one-click **Create Rule** flow (`.tracemap/rules/custom.yml`).
- **Mermaid & JSON Export**: Export any lineage graph directly to Mermaid `flowchart LR` or JSON.

---

## Screenshots

### Home & Repository Picker
![Tracemap Home Page](docs/screenshots/home.png)

### Endpoint & Cross-Service Lineage Explorer
![Tracemap Lineage Explorer](docs/screenshots/explorer.png)

---

## Prerequisites

- **Java 21+**
- **Maven 3.9+**
- **Node.js 20+** and **npm** (only needed to build the React UI from source)

---

## Quick Start (Run Locally)

### 1. Clone & Build

```bash
git clone <your-repo-url>
cd tracemap

# Build the React UI + Java backend fat jar
./scripts/build.sh
```

### 2. Start the Local Web App

```bash
./scripts/tracemap serve
```

This starts a local server bound strictly to `127.0.0.1` on a random port, prints a token-protected URL (and opens your browser automatically):

```text
Tracemap running at: http://127.0.0.1:<port>/?token=<session-token>
Database: ~/.tracemap/tracemap.db
```

### 3. Scan Your Repositories

In the web UI:
1. Paste a local Spring Boot repository path (or click **Browse** to pick a folder).
2. Click **Scan** to index endpoints, jobs, listeners, tables, topics, and cross-service links.
3. Click **Open** to explore the interactive lineage graph, view source snippets, or inspect the **Coverage** report.

*(You can try the included sample repositories under `fixtures/spring-basic`, `fixtures/spring-enterprise`, and `fixtures/multi-repo`.)*

---

## CLI Usage

Tracemap also includes a headless CLI for scripting and CI:

```bash
# Start the local web server
./scripts/tracemap serve [--port 8080] [--db ~/.tracemap/tracemap.db] [--no-open]

# Scan a repository headlessly (incremental by default, --full to force re-parse)
./scripts/tracemap scan /path/to/my-service [--full] [--db ~/.tracemap/tracemap.db]

# Validate custom YAML rules in <repo>/.tracemap/rules/
./scripts/tracemap rules validate /path/to/my-service

# Export a node's lineage to Mermaid or JSON
./scripts/tracemap export <node-id> --format mermaid|json
```

---

## Custom Rules & Service Mappings

To teach Tracemap about internal HTTP clients, message buses, DAOs, or environment variables without modifying the analyzer, add YAML files inside `<your-repo>/.tracemap/` (or edit them directly in the UI under **Rules & Env**):

- `.tracemap/rules/custom.yml` — Custom `http_clients`, `messaging`, `sql`, `entrypoints`, `ignore`, and `overrides` (see [rules/examples/acme-internal.yml](rules/examples/acme-internal.yml)).
- `.tracemap/env.yml` — Values for `${ENV_VAR}` URL/topic placeholders.
- `.tracemap/services.yml` — Service-name and base-URL mappings for cross-repo linking.

---

## Development Mode

Run the backend and Vite UI dev server separately with hot reload:

```bash
# Terminal 1: Backend API on 127.0.0.1:8080
mvn -pl core exec:java -Dexec.mainClass="io.tracemap.core.TracemapMain" -Dexec.args="serve --port 8080 --token dev --no-open"

# Terminal 2: React UI dev server on http://127.0.0.1:5173
cd ui && npm install && npm run dev
```

Open `http://127.0.0.1:5173/?token=dev` in your browser.

---

## Running Tests

```bash
mvn test
```

Integration tests in `core/src/test/java/io/tracemap/core/TracemapIntegrationTest.java` verify:
- Single-repo Spring Boot extraction & SHA-256 incremental re-scans (`fixtures/spring-basic`)
- Meta-annotations, `@Scheduled`, `@KafkaListener`, MyBatis XML, `JdbcTemplate`, `WebClient`, and unresolved tracking (`fixtures/spring-enterprise`)
- Multi-repo cross-service linking and reverse table lineage (`fixtures/multi-repo`)

---

## Security & Privacy

- Binds strictly to `127.0.0.1` with a per-session random token (`X-Tracemap-Token`) and `Host`/`Origin` validation.
- **Read-only** access to scanned repositories; never executes `mvn`, `gradle`, or repository code.
- Automatically redacts configuration keys matching `password`, `secret`, `token`, `api-key`, or `credential`.
- Zero telemetry and zero outbound network calls.

---

## Project Layout

```text
tracemap/
├─ analyzers/java-spring/   # Phase A: project discovery, JavaParser + SymbolSolver, JSqlParser, MyBatis XML
├─ core/                    # Phase B: graph builder, cross-repo linker, SQLite + FTS5 store, Javalin REST/SSE API
├─ rules/builtin/           # Built-in YAML rules for Spring Web, RestTemplate, JdbcTemplate, Kafka, RabbitMQ
├─ ui/                      # React + TypeScript + Vite + React Flow + ELK.js frontend
├─ fixtures/                # Sample Spring Boot repositories for tests and demos
├─ docs/                    # Architecture and rules reference
└─ scripts/                 # build.sh and tracemap launcher
```
