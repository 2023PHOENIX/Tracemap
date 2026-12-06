# Tracemap Rules Reference

Rules are YAML files (`version: 1`) loaded from:
1. `<repo>/.tracemap/rules/*.yml` (highest priority)
2. Built-in rules in `rules/builtin/*.yml`

## Supported Rule Sections

- `http_clients`: Declare internal HTTP client wrappers.
- `messaging`: Declare internal message bus publishers/consumers.
- `sql`: Declare custom DAO / SQL helpers.
- `entrypoints`: Declare custom endpoint/job/listener annotations.
- `ignore`: Ignore noisy types (`type_glob`) or endpoints (`endpoint_glob`).
- `overrides`: Override specific call sites (`<fqn>#<method>:<line>`).

See `rules/examples/acme-internal.yml` for a complete example.
