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
| `oswatcher.diffTreesRecursive` | `TreeDiffRecursiveProcedure.java` | The real one. Called by `graphql-api`, `src/queries.ts` |
| `oswatcher.treeDiff` | `TreeDiffProcedure.java` | Older one-level `Tree` diff, no known caller |
| `oswatcher.getRelationshipTypes` | `GetRelationshipTypes.java` | Template example |
| `oswatcher.allnodes` | `EntityResultExample.java` | Template example |
| `travers.findCoActors` | `TraverseDemo.java` | Template example |
| `Join`, `Last` (functions) | `Join.java`, `Last.java` | Template examples |

Signature, `max_depth` and `status_filter` values, and examples: [README.adoc](README.adoc).

## `diffTreesRecursive` gotchas

- `parent_label` is always added to `filter`. An empty `filter` therefore means "only children with the
  parent's label", not "all": a `Tree` diff with `[]` never reports a `Blob`. Pass `['Tree', 'Blob']`
  for filesystems, `['WinRegKey', 'WinRegValue']` for the registry.
- A `null` `filter` fails unless `max_depth` is 0. Pass a list.
- Recursion enters `Tree`, `WinRegKey` and `Struct`. With `with_intermediates = false`, a node it enters
  is not reported itself, so use `max_depth = 1` to list changed `Struct` nodes. A new or deleted node
  without children (empty directory, empty registry key) is always reported.
- Children are matched by the relationship's `name` property. It must be unique per parent and label
  filter: a duplicate overwrites the first.
- A child without a `hash`, or a relationship without a `name`, is skipped with an error in the Neo4j
  log. The call still succeeds.
