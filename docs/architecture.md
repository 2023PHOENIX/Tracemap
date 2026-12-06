# Tracemap Architecture

## Two-Phase Pipeline

1. **Phase A (`analyzers/java-spring`)**:
   - **Stage 0**: Project discovery (Maven `pom.xml`, Gradle `build.gradle`, source roots, `application*.yml|properties`, `.tracemap/` config).
   - **Stage 1**: File indexing & SHA-256 hashing for incremental cache invalidation.
   - **Stage 2**: Per-file parsing via JavaParser + JSqlParser + DOM/StAX XML (MyBatis) + SnakeYAML -> `FileFacts` JSON.

2. **Phase B (`core/graph`)**:
   - **Stage 3**: Symbol table + Spring bean wiring (`@Service`, `@Component`, `@Repository`, `@Qualifier`, `@Primary`, `@RequiredArgsConstructor`).
   - **Stage 4**: Entry-point extraction (`@RestController`, `@Controller`, meta-annotations, `@Scheduled`, `@KafkaListener`, `@RabbitListener`).
   - **Stage 5**: Call graph construction & Tarjan SCC method summaries.
   - **Stage 6**: Value resolution (constants, `@Value`, config properties, string concatenation, partial values).
   - **Stage 7**: Wrapper inference (fixed-point propagation from known sinks).
   - **Stage 8**: Sink detection (RestTemplate, WebClient, Feign, JPA, JdbcTemplate, MyBatis, Kafka, RabbitMQ, custom YAML rules).
   - **Stage 9**: Cross-repo linking (endpoint index, path normalization, service identity matching).
   - **Stage 10**: Transactional SQLite persistence + coverage report.

## Security Model
- Binds strictly to `127.0.0.1`.
- Per-session random bearer token (`X-Tracemap-Token` or `?token=` for SSE/initial load).
- `Host` and `Origin` header validation.
- Read-only access to scanned repositories; never executes `mvn`, `gradle`, or repo code.
- Path traversal protection on `/fs/list` and `/nodes/{id}/source`.
