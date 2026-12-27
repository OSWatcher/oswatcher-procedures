// Copyright 2021-2026 Mathieu Tarral
// SPDX-License-Identifier: Apache-2.0

package io.oswatcher;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.neo4j.graphdb.*;
import org.neo4j.procedure.*;
import org.neo4j.logging.Log;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

enum DiffStatus {
    NEW, MOD, DEL, UNCHANGED;

    public static DiffStatus fromString(String status) {
        try {
            return DiffStatus.valueOf(status.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid status: " + status + ". Must be one of: NEW, MOD, DEL, UNCHANGED");
        }
    }
}

public class TreeDiffRecursiveProcedure {

    private static final ObjectMapper JSON = new ObjectMapper(); // Jackson comes with Neo4j

    @Context
    public Transaction tx;

    @Context
    public Log log;

    @Procedure(value = "oswatcher.diffTreesRecursive", mode = Mode.READ)
    @Description("Recursively diff two trees with optional max depth")
    public Stream<DiffResult> diffTreesRecursive(
            @Name("parent_label") String parentLabel,
            @Name("base") String baseHash,
            @Name("diffee") String diffeeHash,
            @Name("base_path") String basePath,
            @Name("filter") List<String> filter,
            @Name(value = "max_depth", defaultValue = "-1") long maxDepth,
            @Name(value = "with_intermediates", defaultValue = "false") boolean withIntermediates,
            @Name(value = "status_filter", defaultValue = "[]") List<String> statusFilter,
            @Name(value = "entry_point", defaultValue = "") String entryPoint) {

        // Empty means "all children"; otherwise the parent label is needed for recursion to go deeper
        List<String> effectiveFilter = filter != null ? new ArrayList<>(filter) : new ArrayList<>();
        if (!effectiveFilter.isEmpty()) {
            effectiveFilter.add(parentLabel);
        }

        // Validate and convert status_filter to Set<DiffStatus>
        Set<DiffStatus> effectiveStatusFilter = new HashSet<>();
        if (statusFilter != null && !statusFilter.isEmpty()) {
            for (String s : statusFilter) {
                effectiveStatusFilter.add(DiffStatus.fromString(s)); // Throws if invalid
            }
        }

        log.info("Starting diff between base hash: " + baseHash + " and diffee hash: " + diffeeHash);

        // max_depth=0 means compare nodes themselves (no children)
        if (maxDepth == 0) {
            return diffLeafNodes(parentLabel, baseHash, diffeeHash, basePath, effectiveStatusFilter).stream();
        }

        Node base = findNode(parentLabel, baseHash);
        Node diffee = findNode(parentLabel, diffeeHash);
        if (base == null && diffee == null) {
            log.warn("Both base and diffee nodes are null for path: " + basePath);
            return Stream.empty();
        }

        Manifests manifests = loadManifests();
        Map<String, Set<String>> entryPoints = manifests.entryPoints;
        Set<String> attached = entryPoints.getOrDefault(parentLabel, Set.of());
        Set<String> skippedAtStart;
        if (!entryPoint.isEmpty()) {
            if (!attached.contains(entryPoint)) {
                throw new IllegalArgumentException(entryPoint + " is not an entry point of " + parentLabel);
            }
            skippedAtStart = otherTypes(entryPoint, base, diffee);
        } else {
            // A node is compared by its own children. One whose kind cannot have any (a file) is compared by what is
            // attached to it: there is nothing else the caller can want from it
            skippedAtStart = manifests.containers.contains(parentLabel) ? attached : Set.of();
        }

        // Depth-first walk that computes one row at a time. Diffs of whole images have hundreds of thousands of rows:
        // they must not be held in memory, and the depth of the tree must not be limited by the Java stack.
        Deque<Change> pending = new ArrayDeque<>();
        pushChildren(pending, base, diffee, basePath, 1, effectiveFilter, skippedAtStart);
        return StreamSupport.stream(new Spliterators.AbstractSpliterator<DiffResult>(Long.MAX_VALUE,
                Spliterator.ORDERED | Spliterator.NONNULL) {
            @Override
            public boolean tryAdvance(Consumer<? super DiffResult> action) {
                while (!pending.isEmpty()) {
                    Change change = pending.pop();
                    Set<String> skippedTypes = entryPoints.getOrDefault(change.label, Set.of());
                    boolean recurse = shouldRecurse(change, maxDepth, skippedTypes);
                    if (recurse) {
                        pushChildren(pending, change.base, change.diffee, change.path, change.depth + 1,
                                effectiveFilter, skippedTypes);
                    }
                    if ((withIntermediates || !recurse) && shouldIncludeStatus(change.status, effectiveStatusFilter)) {
                        action.accept(new DiffResult(change.status.name(), change.label, change.path,
                                change.base != null ? change.base.getAllProperties() : null,
                                change.diffee != null ? change.diffee.getAllProperties() : null));
                        return true;
                    }
                }
                return false;
            }
        }, false);
    }

    // entryPoints: relationship types, per label, that attach an extracted resource to a node that does not own it (a
    // file's symbols). A manifest declares one as an edge whose "from" is not one of its own kinds.
    // containers: labels that have children of their own (a directory).
    private record Manifests(Map<String, Set<String>> entryPoints, Set<String> containers) {
    }

    private Manifests loadManifests() {
        Map<String, Set<String>> entryPoints = new HashMap<>();
        Map<String, Set<String>> ownEdges = new HashMap<>();
        try (ResourceIterator<Node> manifests = tx.findNodes(Label.label("Manifest"))) {
            while (manifests.hasNext()) {
                Node node = manifests.next();
                JsonNode manifest;
                try {
                    manifest = JSON.readTree((String) node.getProperty("json"));
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Invalid JSON in manifest " + node.getProperty("name", null), e);
                }
                for (JsonNode edge : manifest.path("edges")) {
                    String from = edge.path("from").asText();
                    (manifest.path("kinds").has(from) ? ownEdges : entryPoints)
                            .computeIfAbsent(from, key -> new HashSet<>()).add(edge.path("rel").asText());
                }
            }
        }
        // A type that also links a kind to its own children must stay followed, or their changes would be lost
        entryPoints.forEach((from, types) -> types.removeAll(ownEdges.getOrDefault(from, Set.of())));
        return new Manifests(entryPoints, ownEdges.keySet());
    }

    private static Set<String> otherTypes(String type, Node... nodes) {
        Set<String> others = new HashSet<>();
        for (Node node : nodes) {
            if (node != null) {
                node.getRelationshipTypes().forEach(other -> others.add(other.name()));
            }
        }
        others.remove(type);
        return others;
    }

    // To be closed by the caller
    private static Stream<Relationship> outgoing(Node node, Set<String> skippedTypes) {
        if (skippedTypes.isEmpty()) {
            return node.getRelationships(Direction.OUTGOING).iterator().stream();
        }
        // Selected by type rather than read and dropped: a binary can have tens of thousands of symbols
        List<RelationshipType> types = new ArrayList<>();
        for (RelationshipType type : node.getRelationshipTypes()) {
            if (!skippedTypes.contains(type.name())) {
                types.add(type);
            }
        }
        return types.isEmpty()
                ? Stream.empty()
                : node.getRelationships(Direction.OUTGOING, types.toArray(RelationshipType[]::new)).iterator().stream();
    }

    // Pairs the children of two nodes (either may be null) and pushes them so that they pop in name order
    private void pushChildren(Deque<Change> pending, Node base, Node diffee, String path, int depth,
            List<String> filter, Set<String> skippedTypes) {
        Map<String, List<NodeInfo>> baseEntries = base != null
                ? collectNodeInfo(base, filter, skippedTypes) : new HashMap<>();
        Map<String, List<NodeInfo>> diffeeEntries = diffee != null
                ? collectNodeInfo(diffee, filter, skippedTypes) : new HashMap<>();

        // Create a TreeSet to store all keys in sorted order
        Set<String> allKeys = new TreeSet<>(baseEntries.keySet());
        allKeys.addAll(diffeeEntries.keySet());

        List<Change> changes = new ArrayList<>();
        for (String name : allKeys) {
            // Not java.nio.file.Paths: registry names are free text, and it would alter "http://x/" or reject a NUL
            String currentPath = path.endsWith("/") ? path + name : path + "/" + name;
            List<NodeInfo> baseInfos = baseEntries.getOrDefault(name, List.of());
            List<NodeInfo> diffeeInfos = new ArrayList<>(diffeeEntries.getOrDefault(name, List.of()));

            // A name can repeat (two structs called "context"): pair identical nodes first, then nodes of one label.
            // What is left has no counterpart: added, removed, or replaced by a node of another label
            List<NodeInfo> changed = new ArrayList<>();
            for (NodeInfo baseInfo : baseInfos) {
                NodeInfo same = takeMatch(diffeeInfos, baseInfo, true);
                if (same == null) {
                    changed.add(baseInfo);
                } else {
                    changes.add(new Change(DiffStatus.UNCHANGED, baseInfo.label, baseInfo.node, same.node, currentPath,
                            depth));
                }
            }
            for (NodeInfo baseInfo : changed) {
                NodeInfo diffeeInfo = takeMatch(diffeeInfos, baseInfo, false);
                changes.add(diffeeInfo == null
                        ? new Change(DiffStatus.DEL, baseInfo.label, baseInfo.node, null, currentPath, depth)
                        : new Change(DiffStatus.MOD, baseInfo.label, baseInfo.node, diffeeInfo.node, currentPath,
                                depth));
            }
            for (NodeInfo diffeeInfo : diffeeInfos) {
                changes.add(new Change(DiffStatus.NEW, diffeeInfo.label, null, diffeeInfo.node, currentPath, depth));
            }
        }
        for (int i = changes.size() - 1; i >= 0; i--) {
            pending.push(changes.get(i));
        }
    }

    // Removes and returns the first candidate with the same label, and the same hash if asked
    private static NodeInfo takeMatch(List<NodeInfo> candidates, NodeInfo info, boolean sameHash) {
        for (Iterator<NodeInfo> it = candidates.iterator(); it.hasNext();) {
            NodeInfo candidate = it.next();
            if (candidate.label.equals(info.label) && (!sameHash || candidate.hash.equals(info.hash))) {
                it.remove();
                return candidate;
            }
        }
        return null;
    }

    // A null hash means the node is absent on that side; a hash that matches nothing is a caller error
    private Node findNode(String label, String hash) {
        if (hash == null) {
            return null;
        }
        Node node = tx.findNode(Label.label(label), "hash", hash);
        if (node == null) {
            throw new IllegalArgumentException("No " + label + " node with hash " + hash);
        }
        return node;
    }

    private static boolean shouldRecurse(Change change, long maxDepth, Set<String> skippedTypes) {
        // max_depth: 0 = compare the nodes themselves (handled at entry), 1 = immediate children only, -1 = unlimited
        if ((maxDepth != -1 && change.depth >= maxDepth) || change.status == DiffStatus.UNCHANGED) {
            return false; // the children of unchanged nodes are guaranteed identical by hash
        }
        // A node without children (file, empty directory) has no descendant to stand for it, so it is reported itself
        return hasChildren(change.diffee, skippedTypes) || hasChildren(change.base, skippedTypes);
    }

    private static boolean hasChildren(Node node, Set<String> skippedTypes) {
        if (node == null) {
            return false;
        }
        try (Stream<Relationship> relationships = outgoing(node, skippedTypes)) {
            return relationships.anyMatch(r -> r.hasProperty("name") && r.getEndNode().hasProperty("hash"));
        }
    }

    private List<DiffResult> diffLeafNodes(String parentLabel, String baseHash, String diffeeHash,
            String path, Set<DiffStatus> statusFilter) {
        List<DiffResult> results = new ArrayList<>();

        Node base = findNode(parentLabel, baseHash);
        Node diffee = findNode(parentLabel, diffeeHash);

        if (base == null && diffee == null) {
            log.warn("Both base and diffee leaf nodes are null for path: " + path);
            return results;
        }

        Map<String, Object> baseProps = base != null ? base.getAllProperties() : null;
        Map<String, Object> diffeeProps = diffee != null ? diffee.getAllProperties() : null;

        DiffStatus status;
        if (base == null && diffee != null) {
            status = DiffStatus.NEW;
        } else if (base != null && diffee == null) {
            status = DiffStatus.DEL;
        } else if (!baseHash.equals(diffeeHash)) {
            status = DiffStatus.MOD;
        } else {
            status = DiffStatus.UNCHANGED;
        }

        if (shouldIncludeStatus(status, statusFilter)) {
            results.add(new DiffResult(status.name(), parentLabel, path, baseProps, diffeeProps));
        }

        return results;
    }

    private boolean shouldIncludeStatus(DiffStatus status, Set<DiffStatus> statusFilter) {
        if (status == DiffStatus.UNCHANGED) {
            // UNCHANGED requires explicit opt-in (not included in empty filter)
            return statusFilter.contains(status);
        }
        return statusFilter.isEmpty() || statusFilter.contains(status);
    }

    private Map<String, List<NodeInfo>> collectNodeInfo(Node root, List<String> filter, Set<String> skippedTypes) {
        Map<String, List<NodeInfo>> info = new HashMap<>();
        try (Stream<Relationship> relationships = outgoing(root, skippedTypes)) {
            relationships.forEach(r -> {
                if (!r.hasProperty("name")) {
                    return; // not a child entry, e.g. Blob -> MimeType
                }
                Node child = r.getEndNode();
                try {
                    String childLabel = child.getLabels().iterator().next().name();

                    if (filter.isEmpty() || filter.contains(childLabel)) {
                        String name = (String) r.getProperty("name");
                        info.computeIfAbsent(name, key -> new ArrayList<>(1)).add(new NodeInfo(
                                child,
                                childLabel,
                                (String) child.getProperty("hash")));
                    }
                } catch (Exception e) {
                    log.error("Error collecting node info: " + e.getMessage() +
                            ", Root node: " + root +
                            ", Relationship type: " + r.getType().name() +
                            ", Child node: " + child);
                }
            });
        }
        // Relationship order is arbitrary: sort so that the same two nodes always give the same diff
        for (List<NodeInfo> sameName : info.values()) {
            sameName.sort(Comparator.comparing((NodeInfo node) -> node.hash).thenComparing(node -> node.label));
        }
        return info;
    }

    private record NodeInfo(Node node, String label, String hash) {
    }

    // One pair of children still to be reported; depth is 1 for the children of the nodes being compared
    private record Change(DiffStatus status, String label, Node base, Node diffee, String path, int depth) {
    }

    public static class DiffResult {
        public String status;
        public String type;
        public String path;
        public Map<String, Object> old_props;
        public Map<String, Object> new_props;

        public DiffResult(String status, String type, String path,
                Map<String, Object> old_props, Map<String, Object> new_props) {
            this.status = status;
            this.type = type;
            this.path = path;
            this.old_props = old_props;
            this.new_props = new_props;
        }
    }
}
