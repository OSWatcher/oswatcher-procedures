# oswatcher-procedures

Neo4j plugin (one JAR) that diffs two nodes of the OSWatcher Merkle graph.

## Build and test

Requires JDK 17 or later. `./mvnw` downloads Maven. There are no environment variables and no linter.

| Command | Notes |
|---|---|
| `./mvnw clean package` | Tests, then `target/oswatcher-procedures-<version>.jar`. This is what CI runs |
| `./mvnw clean package -DskipTests` | JAR only. This is what the Dockerfile runs |
| `./mvnw test` | Tests only. They start an embedded Neo4j (`neo4j-harness`); no Docker or database needed |

`pom.xml` builds against Neo4j 5.26, the version the Compose stack runs.

## Deployment

The Docker image only holds the JAR and copies it to `/plugin` when run. The Compose stack mounts that
as Neo4j's plugin directory: [`../oswatcher/AGENTS.md`](../oswatcher/AGENTS.md) (repo
`OSWatcher/oswatcher`). Neo4j loads plugins at startup, so restart it after replacing the JAR.

CI runs the tests, then publishes `ghcr.io/oswatcher/oswatcher-procedures`: `latest` from `master`, plus version tags from
`v*` git tags.

## Procedures

Sources are in `src/main/java/io/oswatcher/`, tests in `src/test/java/io/oswatcher/`.

| Name | File | Use |
|---|---|---|
| `oswatcher.diffTreesRecursive` | `TreeDiffRecursiveProcedure.java` | Called by `graphql-api`, `src/queries.ts` |

Signature, `max_depth` and `status_filter` values, and examples: [README.adoc](README.adoc).

## `diffTreesRecursive` gotchas

- An empty or `null` `filter` means all children. `parent_label` is added to any other `filter`, so
  `['Blob']` on a `Tree` returns directories too.
- Recursion enters every changed node that has children (named edge, `hash` on the child), whatever its label.
  With `with_intermediates = false`, a node it enters is not reported itself, so use `max_depth = 1` to list
  changed `Struct` nodes. A changed node without children (file, empty directory) is always reported.
- Entry points (`Blob` to `Symbol`, `Struct`, `WinRegKey`) are followed only from the node the call starts on, never
  below it, whatever the `filter`. `entry_point` names the one to follow. Without it, a start node whose kind has
  children of its own (`Tree`) is compared by them alone, and one that has none (`Blob`) by all that is attached to it.
  They are read from the `(:Manifest {name, json})` nodes: an edge
  whose `from` is not a kind of the same manifest. **Without `Manifest` nodes, a filesystem diff with an empty
  filter descends into every changed binary.**
- Children are matched by the relationship's `name` property. When a name repeats under one parent,
  identical nodes are paired first, then nodes of the same label in hash order.
- A relationship without a `name` (`HAS_MIME_TYPE`) is not a child and is ignored. A child without a
  `hash` is skipped with an error in the Neo4j log; the call still succeeds.
