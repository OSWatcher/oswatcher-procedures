// Copyright 2021-2026 Mathieu Tarral
// SPDX-License-Identifier: Apache-2.0

package io.oswatcher;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Values;
import org.neo4j.graphdb.Label;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;
import org.neo4j.logging.NullLog;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TreeDiffRecursiveProcedureTest {

    private Neo4j embeddedDatabaseServer;

    @BeforeAll
    void initializeNeo4j() {
        this.embeddedDatabaseServer = Neo4jBuilders.newInProcessBuilder()
                .withProcedure(TreeDiffRecursiveProcedure.class)
                .build();
        embeddedDatabaseServer.defaultDatabaseService().executeTransactionally("""
                CREATE (:Manifest {name: 'filesystem', version: 1, json: $filesystem}),
                       (:Manifest {name: 'permits', version: 1, json: $permits}),
                       (:Manifest {name: 'symbols', version: 1, json: $symbols}),
                       (:Manifest {name: 'toy', version: 1, json: $toy})
                """, Map.of("filesystem", """
                {"kinds": {"Tree": {}, "Blob": {}},
                 "edges": [{"from": "Commit", "rel": "OWNS_FILESYSTEM", "to": "Tree"},
                           {"from": "Tree", "rel": "HAS_CHILD_TREE", "to": "Tree"},
                           {"from": "Tree", "rel": "HAS_CHILD_BLOB", "to": "Blob"}]}
                """, "permits", """
                {"kinds": {"Permit": {}},
                 "edges": [{"from": "Tree", "rel": "HAS_PERMIT", "to": "Permit"}]}
                """, "symbols", """
                {"kinds": {"Symbol": {}, "Struct": {}, "StructField": {}},
                 "edges": [{"from": "Blob", "rel": "HAS_SYMBOL", "to": "Symbol"},
                           {"from": "Blob", "rel": "HAS_STRUCT", "to": "Struct"},
                           {"from": "Struct", "rel": "HAS_FIELD", "to": "StructField"}]}
                """, "toy", """
                {"kinds": {"Galaxy": {}, "Star": {}, "Planet": {}},
                 "edges": [{"from": "Blob", "rel": "SHOWS", "to": "Galaxy"},
                           {"from": "Galaxy", "rel": "HOLDS", "to": "Star"},
                           {"from": "Star", "rel": "ORBITED_BY", "to": "Planet"}]}
                """));
    }

    @AfterAll
    void closeNeo4j() {
        this.embeddedDatabaseServer.close();
    }

    @Test
    void diffLeafNodes_sameHash_unchanged() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create two Blob nodes with the same hash
            session.run("CREATE (:Blob {hash: 'abc123', content: 'hello world', size: 11})");

            // max_depth=0 means compare nodes themselves (no children)
            var records = session
                    .run("""
                            CALL oswatcher.diffTreesRecursive('Blob', 'abc123', 'abc123', '/test/path', [], 0, false, ['UNCHANGED'])
                            YIELD status, type, path, old_props, new_props
                            RETURN status, type, path, old_props, new_props
                            """)
                    .list();

            assertThat(records).hasSize(1);
            Record record = records.get(0);
            assertThat(record.get("status").asString()).isEqualTo("UNCHANGED");
            assertThat(record.get("type").asString()).isEqualTo("Blob");
            assertThat(record.get("path").asString()).isEqualTo("/test/path");
            assertThat(record.get("old_props").asMap()).containsEntry("hash", "abc123");
            assertThat(record.get("new_props").asMap()).containsEntry("hash", "abc123");
        }
    }

    @Test
    void diffLeafNodes_differentHash_modified() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create two Blob nodes with different hashes
            session.run("CREATE (:Blob {hash: 'hash1', content: 'old content', size: 11})");
            session.run("CREATE (:Blob {hash: 'hash2', content: 'new content', size: 11})");

            // max_depth=0 means compare nodes themselves (no children)
            var records = session.run("""
                    CALL oswatcher.diffTreesRecursive('Blob', 'hash1', 'hash2', '/modified/blob', [], 0, false, [])
                    YIELD status, type, path, old_props, new_props
                    RETURN status, type, path, old_props, new_props
                    """).list();

            assertThat(records).hasSize(1);
            Record record = records.get(0);
            assertThat(record.get("status").asString()).isEqualTo("MOD");
            assertThat(record.get("type").asString()).isEqualTo("Blob");
            assertThat(record.get("path").asString()).isEqualTo("/modified/blob");
            assertThat(record.get("old_props").asMap()).containsEntry("content", "old content");
            assertThat(record.get("new_props").asMap()).containsEntry("content", "new content");
        }
    }

    @Test
    void diffLeafNodes_baseOnly_deleted() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create only a base Blob node
            session.run("CREATE (:Blob {hash: 'deleted_hash', content: 'will be deleted', size: 15})");

            // max_depth=0 means compare nodes themselves (no children)
            var records = session.run("""
                    CALL oswatcher.diffTreesRecursive('Blob', 'deleted_hash', null, '/deleted/blob', [], 0, false, [])
                    YIELD status, type, path, old_props, new_props
                    RETURN status, type, path, old_props, new_props
                    """).list();

            assertThat(records).hasSize(1);
            Record record = records.get(0);
            assertThat(record.get("status").asString()).isEqualTo("DEL");
            assertThat(record.get("type").asString()).isEqualTo("Blob");
            assertThat(record.get("path").asString()).isEqualTo("/deleted/blob");
            assertThat(record.get("old_props").asMap()).containsEntry("hash", "deleted_hash");
            assertThat(record.get("new_props").isNull()).isTrue();
        }
    }

    @Test
    void diffLeafNodes_diffeeOnly_new() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create only a diffee Blob node
            session.run("CREATE (:Blob {hash: 'new_hash', content: 'brand new', size: 9})");

            // max_depth=0 means compare nodes themselves (no children)
            var records = session.run("""
                    CALL oswatcher.diffTreesRecursive('Blob', null, 'new_hash', '/new/blob', [], 0, false, [])
                    YIELD status, type, path, old_props, new_props
                    RETURN status, type, path, old_props, new_props
                    """).list();

            assertThat(records).hasSize(1);
            Record record = records.get(0);
            assertThat(record.get("status").asString()).isEqualTo("NEW");
            assertThat(record.get("type").asString()).isEqualTo("Blob");
            assertThat(record.get("path").asString()).isEqualTo("/new/blob");
            assertThat(record.get("old_props").isNull()).isTrue();
            assertThat(record.get("new_props").asMap()).containsEntry("hash", "new_hash");
        }
    }

    @Test
    void diffLeafNodes_statusFilter_excludesNonMatching() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create two Blob nodes with different hashes (would be MOD)
            session.run("CREATE (:Blob {hash: 'filter_hash1', content: 'content1'})");
            session.run("CREATE (:Blob {hash: 'filter_hash2', content: 'content2'})");

            // max_depth=0 means compare nodes themselves (no children)
            // Filter for only NEW status - should return empty since it's a MOD
            var records = session
                    .run("""
                            CALL oswatcher.diffTreesRecursive('Blob', 'filter_hash1', 'filter_hash2', '/filtered', [], 0, false, ['NEW'])
                            YIELD status, type, path, old_props, new_props
                            RETURN status, type, path, old_props, new_props
                            """)
                    .list();

            assertThat(records).isEmpty();
        }
    }

    @Test
    void diffLeafNodes_unchangedNotIncludedByDefault() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Create a Blob node (same hash for base and diffee)
            session.run("CREATE (:Blob {hash: 'unchanged_default', content: 'same'})");

            // max_depth=0 means compare nodes themselves (no children)
            // Empty status filter should NOT include UNCHANGED
            var records = session
                    .run("""
                            CALL oswatcher.diffTreesRecursive('Blob', 'unchanged_default', 'unchanged_default', '/unchanged', [], 0, false, [])
                            YIELD status, type, path, old_props, new_props
                            RETURN status, type, path, old_props, new_props
                            """)
                    .list();

            assertThat(records).isEmpty();
        }
    }

    @Test
    void diffLeafNodes_bothNull_returnsEmpty() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // max_depth=0 means compare nodes themselves (no children)
            var records = session.run("""
                    CALL oswatcher.diffTreesRecursive('Blob', null, null, '/empty', [], 0, false, [])
                    YIELD status, type, path, old_props, new_props
                    RETURN status, type, path, old_props, new_props
                    """).list();

            assertThat(records).isEmpty();
        }
    }

    @Test
    void diffTrees_directoryReplacedByFile_reportsBothSides() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // usr-merge: /bin is a directory on one side and a symlink (Blob) on the other
            session.run("""
                    CREATE (:Tree {hash: 'type_dir'})-[:HAS_CHILD_TREE {name: 'bin'}]->(:Tree {hash: 'type_bin'})
                               -[:HAS_CHILD_BLOB {name: 'ls'}]->(:Blob {hash: 'type_ls'}),
                           (:Tree {hash: 'type_file'})-[:HAS_CHILD_BLOB {name: 'bin'}]->(:Blob {hash: 'type_link'})
                    """).consume();

            assertThat(diffTypes(session, "type_dir", "type_file")).containsExactly("DEL Blob /bin/ls", "NEW Blob /bin");
            assertThat(diffTypes(session, "type_file", "type_dir")).containsExactly("DEL Blob /bin", "NEW Blob /bin/ls");
        }
    }

    @Test
    void unknownHash_fails() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("CREATE (:Tree {hash: 'known'})-[:HAS_CHILD_BLOB {name: 'f'}]->(:Blob {hash: 'known_f'})")
                    .consume();

            for (int maxDepth : new int[] { 0, -1 }) {
                assertThatThrownBy(() -> session.run("""
                        CALL oswatcher.diffTreesRecursive('Tree', 'typo', 'known', '/', ['Blob'], $maxDepth, false, [])
                        """, Map.of("maxDepth", maxDepth)).consume())
                        .as("max_depth " + maxDepth)
                        .hasMessageContaining("No Tree node with hash typo");
            }
        }
    }

    @Test
    void childlessNodes_reportedWithoutIntermediates() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("""
                    CREATE (:Tree {hash: 'no_dir'}),
                           (:Tree {hash: 'empty_dir'})-[:HAS_CHILD_TREE {name: 'empty'}]->(:Tree {hash: 'empty'}),
                           (:Struct {hash: 'struct1'})-[:HAS_FIELD {name: 'Flink'}]->(:StructField {hash: 'field1'}),
                           (:Struct {hash: 'struct2'})-[:HAS_FIELD {name: 'Flink'}]->(:StructField {hash: 'field2'})
                    """).consume();

            assertThat(diffTypes(session, "no_dir", "empty_dir")).containsExactly("NEW Tree /empty");
            assertThat(diffTypes(session, "empty_dir", "no_dir")).containsExactly("DEL Tree /empty");
            assertThat(diffTypes(session, "Struct", "struct1", "struct2", List.of("StructField")))
                    .containsExactly("MOD StructField /Flink");
        }
    }

    @Test
    void emptyOrNullFilter_includesAllNamedChildren() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("""
                    CREATE (:Tree {hash: 'all_old'})-[:HAS_CHILD_BLOB {name: 'f'}]->(:Blob {hash: 'all_f1'}),
                           (:Tree {hash: 'all_new'})-[:HAS_CHILD_BLOB {name: 'f'}]->(b:Blob {hash: 'all_f2'}),
                           (b)-[:HAS_SYMBOL {name: 'main'}]->(:Symbol {hash: 'all_main'}),
                           (b)-[:HAS_MIME_TYPE]->(:MimeType {mime: 'text/plain'})
                    """).consume();

            assertThat(diffTypes(session, "Tree", "all_old", "all_new", List.of())).containsExactly("MOD Blob /f");
            assertThat(diffTypes(session, "Tree", "all_old", "all_new", null)).containsExactly("MOD Blob /f");
            assertThat(diffTypes(session, "Blob", "all_f1", "all_f2", List.of())).containsExactly("NEW Symbol /main");
        }
    }

    @Test
    void inventedKinds_areFollowedAsDeepAsTheyGo() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Two versions of one resource: "sol" goes from container to leaf, "vega" from leaf to container
            session.run("""
                    CREATE (dir1:Tree {hash: 'sky1'})-[:HAS_CHILD_BLOB {name: 'sky'}]->(old:Blob {hash: 'sky_f1'}),
                           (dir2:Tree {hash: 'sky2'})-[:HAS_CHILD_BLOB {name: 'sky'}]->(new:Blob {hash: 'sky_f2'}),
                           (old)-[:SHOWS {name: 'milky'}]->(g1:Galaxy {hash: 'g1'}),
                           (new)-[:SHOWS {name: 'milky'}]->(g2:Galaxy {hash: 'g2'}),
                           (g1)-[:HOLDS {name: 'mira'}]->(m1:Star {hash: 'm1'}),
                           (g2)-[:HOLDS {name: 'mira'}]->(m2:Star {hash: 'm2'}),
                           (m1)-[:ORBITED_BY {name: 'b'}]->(:Planet {hash: 'b1'}),
                           (m2)-[:ORBITED_BY {name: 'b'}]->(:Planet {hash: 'b2'}),
                           (m2)-[:ORBITED_BY {name: 'c'}]->(:Planet {hash: 'c'}),
                           (g1)-[:HOLDS {name: 'sol'}]->(:Star {hash: 's1'})
                               -[:ORBITED_BY {name: 'earth'}]->(:Planet {hash: 'earth'}),
                           (g2)-[:HOLDS {name: 'sol'}]->(:Planet {hash: 's2'}),
                           (g1)-[:HOLDS {name: 'vega'}]->(:Planet {hash: 'v1'}),
                           (g2)-[:HOLDS {name: 'vega'}]->(:Star {hash: 'v2'})
                               -[:ORBITED_BY {name: 'd'}]->(:Planet {hash: 'd'})
                    """).consume();

            var expected = List.of("MOD Planet /milky/mira/b", "NEW Planet /milky/mira/c", "DEL Planet /milky/sol/earth",
                    "NEW Planet /milky/sol", "DEL Planet /milky/vega", "NEW Planet /milky/vega/d");
            assertThat(diffTypes(session, "Blob", "sky_f1", "sky_f2", List.of()))
                    .containsExactlyElementsOf(expected);
            // From the directory the file is a leaf, whatever the filter names: its resources are another diff
            assertThat(diffTypes(session, "Tree", "sky1", "sky2", List.of())).containsExactly("MOD Blob /sky");
            assertThat(diffTypes(session, "Tree", "sky1", "sky2", List.of("Blob", "Galaxy", "Star", "Planet")))
                    .containsExactly("MOD Blob /sky");
        }
    }

    @Test
    void entryPointOfADirectory_isFollowedOnlyWhenNamed() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("""
                    CREATE (old:Tree {hash: 'permit1'})-[:HAS_CHILD_TREE {name: 'bin'}]->(bin1:Tree {hash: 'permit_b1'})
                               -[:HAS_CHILD_BLOB {name: 'su'}]->(:Blob {hash: 'permit_su1'}),
                           (new:Tree {hash: 'permit2'})-[:HAS_CHILD_TREE {name: 'bin'}]->(bin2:Tree {hash: 'permit_b2'})
                               -[:HAS_CHILD_BLOB {name: 'su'}]->(:Blob {hash: 'permit_su2'}),
                           (old)-[:HAS_PERMIT {name: '/bin/su'}]->(:Permit {hash: 'permit_p1'}),
                           (new)-[:HAS_PERMIT {name: '/bin/su'}]->(:Permit {hash: 'permit_p2'}),
                           (bin2)-[:HAS_PERMIT {name: '/su'}]->(:Permit {hash: 'permit_p3'})
                    """).consume();

            for (var filter : List.of(List.<String>of(), List.of("Blob"), List.of("Blob", "Permit"))) {
                assertThat(diffTypes(session, "Tree", "permit1", "permit2", filter)).as("filter " + filter)
                        .containsExactly("MOD Blob /bin/su");
            }
            // The directories below the root are not part of it, although the filter always has the parent label
            for (int maxDepth : new int[] { 1, -1 }) {
                assertThat(session.run("""
                        CALL oswatcher.diffTreesRecursive('Tree', 'permit1', 'permit2', '', ['Permit'], $maxDepth, false,
                            [], 'HAS_PERMIT')
                        YIELD status, type, path
                        RETURN status + ' ' + type + ' ' + path AS row
                        """, Map.of("maxDepth", maxDepth)).list(r -> r.get("row").asString()))
                        .containsExactly("MOD Permit //bin/su");
            }
            assertThatThrownBy(() -> session.run("""
                    CALL oswatcher.diffTreesRecursive('Tree', 'permit1', 'permit2', '', [], -1, false, [], 'HAS_SYMBOL')
                    """).consume()).hasMessageContaining("HAS_SYMBOL is not an entry point of Tree");
        }
    }

    @Test
    void undeclaredKinds_areFollowed() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("""
                    CREATE (:Shelf {hash: 'shelf1'})-[:CARRIES {name: 'box'}]->(:Box {hash: 'box1'})
                               -[:WRAPS {name: 'toy'}]->(:Toy {hash: 'toy1'})-[:HAS_PART {name: 'leg'}]->(:Part {hash: 'leg1'}),
                           (:Shelf {hash: 'shelf2'})-[:CARRIES {name: 'box'}]->(:Box {hash: 'box2'})
                               -[:WRAPS {name: 'toy'}]->(:Toy {hash: 'toy2'})-[:HAS_PART {name: 'leg'}]->(:Part {hash: 'leg2'})
                    """).consume();

            assertThat(diffTypes(session, "Shelf", "shelf1", "shelf2", List.of()))
                    .containsExactly("MOD Part /box/toy/leg");
        }
    }

    @Test
    void paths_keepRegistryNamesUnchanged() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            var names = List.of("", "a\0b", "http://x", "http://x/");
            session.run("""
                    CREATE (:WinRegKey {hash: 'names_old'}), (:WinRegKey {hash: 'names_new'})
                           -[:HAS_CHILD {name: 'key'}]->(k:WinRegKey {hash: 'names_key'})
                    WITH k UNWIND $names AS name
                    CREATE (k)-[:HAS_CHILD {name: name}]->(:WinRegValue {hash: 'names_' + name})
                    """, Map.of("names", names)).consume();

            assertThat(diffTypes(session, "WinRegKey", "names_old", "names_new", List.of("WinRegValue")))
                    .containsExactlyElementsOf(names.stream().map(name -> "NEW WinRegValue /key/" + name).toList());
        }
    }

    @Test
    void duplicateNames_pairIdenticalNodesFirst() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            // Binaries dup1 and dup2 each have two structs called "context"; dup_b is in all three binaries
            session.run("""
                    CREATE (one:Blob {hash: 'dup1'}), (two:Blob {hash: 'dup2'}), (three:Blob {hash: 'dup3'}),
                           (a:Struct {hash: 'dup_a'}), (b:Struct {hash: 'dup_b'}), (c:Struct {hash: 'dup_c'}),
                           (one)-[:HAS_STRUCT {name: 'context'}]->(a), (one)-[:HAS_STRUCT {name: 'context'}]->(b),
                           (two)-[:HAS_STRUCT {name: 'context'}]->(b), (two)-[:HAS_STRUCT {name: 'context'}]->(c),
                           (three)-[:HAS_STRUCT {name: 'context'}]->(b)
                    """).consume();

            assertThat(diffHashes(session, "dup1", "dup2")).containsExactly("UNCHANGED dup_b dup_b", "MOD dup_a dup_c");
            assertThat(diffHashes(session, "dup1", "dup3")).containsExactly("UNCHANGED dup_b dup_b", "DEL dup_a -");

            // No identical node: paired in hash order, whatever the order the relationships were created in
            session.run("""
                    CREATE (old:Blob {hash: 'dup4'}), (new:Blob {hash: 'dup5'})
                    CREATE (old)-[:HAS_STRUCT {name: 'context'}]->(:Struct {hash: 'dup_d'})
                    CREATE (old)-[:HAS_STRUCT {name: 'context'}]->(:Struct {hash: 'dup_e'})
                    CREATE (new)-[:HAS_STRUCT {name: 'context'}]->(:Struct {hash: 'dup_g'})
                    CREATE (new)-[:HAS_STRUCT {name: 'context'}]->(:Struct {hash: 'dup_f'})
                    """).consume();
            assertThat(diffHashes(session, "dup4", "dup5")).containsExactly("MOD dup_d dup_f", "MOD dup_e dup_g");
        }
    }

    @Test
    void veryDeepTree_doesNotOverflowTheStack() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            int depth = 5000;
            session.run("CREATE INDEX tree_hash IF NOT EXISTS FOR (t:Tree) ON (t.hash)").consume();
            session.run("CALL db.awaitIndexes()").consume();
            session.run("UNWIND range(0, $depth) AS i CREATE (:Tree {hash: 'deep' + i})", Map.of("depth", depth))
                    .consume();
            session.run("""
                    UNWIND range(1, $depth) AS i
                    MATCH (parent:Tree {hash: 'deep' + (i - 1)}), (child:Tree {hash: 'deep' + i})
                    CREATE (parent)-[:HAS_CHILD_TREE {name: 'd'}]->(child)
                    """, Map.of("depth", depth)).consume();

            assertThat(diffTypes(session, null, "deep0")).containsExactly("NEW Tree " + "/d".repeat(depth));
        }
    }

    @Test
    void rows_areInDepthFirstNameOrder() {
        try (
                var driver = GraphDatabase.driver(embeddedDatabaseServer.boltURI());
                var session = driver.session()) {
            session.run("""
                    CREATE (root:Tree {hash: 'order'}), (a:Tree {hash: 'order_a'}),
                           (root)-[:HAS_CHILD_BLOB {name: 'c'}]->(:Blob {hash: 'order_c'}),
                           (root)-[:HAS_CHILD_TREE {name: 'a'}]->(a),
                           (root)-[:HAS_CHILD_BLOB {name: 'b'}]->(:Blob {hash: 'order_b'}),
                           (a)-[:HAS_CHILD_BLOB {name: 'z'}]->(:Blob {hash: 'order_z'}),
                           (a)-[:HAS_CHILD_BLOB {name: 'y'}]->(:Blob {hash: 'order_y'})
                    """).consume();

            assertThat(diffTypes(session, null, "order"))
                    .containsExactly("NEW Blob /a/y", "NEW Blob /a/z", "NEW Blob /b", "NEW Blob /c");
        }
    }

    @Test
    void rows_areReadOnlyWhenConsumed() {
        var db = embeddedDatabaseServer.defaultDatabaseService();
        db.executeTransactionally("""
                CREATE (root:Tree {hash: 'lazy'}), (root)-[:HAS_CHILD_BLOB {name: 'a'}]->(:Blob {hash: 'lazy_a'}),
                       (root)-[:HAS_CHILD_BLOB {name: 'b'}]->(:Blob {hash: 'lazy_b'})
                """);
        try (var tx = db.beginTx()) {
            var procedure = new TreeDiffRecursiveProcedure();
            procedure.tx = tx;
            procedure.log = NullLog.getInstance();
            var rows = procedure.diffTreesRecursive("Tree", null, "lazy", "/", List.of(), -1, false, List.of(), "")
                    .iterator();
            assertThat(rows.next().path).isEqualTo("/a");

            // A row already built would not see this
            tx.findNode(Label.label("Blob"), "hash", "lazy_b").setProperty("changed", true);
            assertThat(rows.next().new_props).containsEntry("changed", true);
        }
    }

    private static List<String> diffHashes(Session session, String base, String diffee) {
        return session.run("""
                CALL oswatcher.diffTreesRecursive('Blob', $base, $diffee, '/', ['Struct'], 1, false,
                    ['NEW', 'MOD', 'DEL', 'UNCHANGED'])
                YIELD status, old_props, new_props
                RETURN status + ' ' + coalesce(old_props.hash, '-') + ' ' + coalesce(new_props.hash, '-') AS row
                """, Map.of("base", base, "diffee", diffee)).list(r -> r.get("row").asString());
    }

    private static List<String> diffTypes(Session session, String base, String diffee) {
        return diffTypes(session, "Tree", base, diffee, List.of("Blob"));
    }

    private static List<String> diffTypes(Session session, String label, String base, String diffee,
            List<String> filter) {
        return session.run("""
                CALL oswatcher.diffTreesRecursive($label, $base, $diffee, '/', $filter, -1, false, [])
                YIELD status, type, path
                RETURN status + ' ' + type + ' ' + path AS row
                """, Values.parameters("label", label, "base", base, "diffee", diffee, "filter", filter)).list(r -> r.get("row").asString());
    }
}
