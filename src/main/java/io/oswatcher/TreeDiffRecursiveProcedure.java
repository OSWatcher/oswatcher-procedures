// Copyright 2021-2026 Mathieu Tarral
// SPDX-License-Identifier: Apache-2.0

package io.oswatcher;

import org.neo4j.graphdb.*;
import org.neo4j.procedure.*;
import org.neo4j.logging.Log;
import java.util.*;
import java.util.stream.Stream;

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
            @Name(value = "status_filter", defaultValue = "[]") List<String> statusFilter) {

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

        List<DiffResult> results = new ArrayList<>();
        diffRecursive(parentLabel, baseHash, diffeeHash, basePath, 0, maxDepth, withIntermediates, effectiveFilter,
                effectiveStatusFilter, results);

        log.info("Diff process completed. Total results: " + results.size());

        return results.stream();
    }

    private void diffRecursive(String parentLabel, String baseHash, String diffeeHash, String path, int depth,
            long maxDepth, boolean withIntermediates, List<String> filter, Set<DiffStatus> statusFilter,
            List<DiffResult> results) {

        Node base = findNode(parentLabel, baseHash);
        Node diffee = findNode(parentLabel, diffeeHash);

        if (base == null && diffee == null) {
            log.warn("Both base and diffee nodes are null for path: " + path);
            return;
        }

        Map<String, List<NodeInfo>> baseEntries = base != null ? collectNodeInfo(base, filter) : new HashMap<>();
        Map<String, List<NodeInfo>> diffeeEntries = diffee != null ? collectNodeInfo(diffee, filter) : new HashMap<>();

        // Create a TreeSet to store all keys in sorted order
        Set<String> allKeys = new TreeSet<>(baseEntries.keySet());
        allKeys.addAll(diffeeEntries.keySet());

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
                } else if (shouldIncludeStatus(DiffStatus.UNCHANGED, statusFilter)) {
                    // No recursion needed - children are guaranteed identical by hash
                    results.add(new DiffResult("UNCHANGED", baseInfo.label, currentPath, baseInfo.properties,
                            same.properties));
                }
            }
            for (NodeInfo baseInfo : changed) {
                NodeInfo diffeeInfo = takeMatch(diffeeInfos, baseInfo, false);
                if (diffeeInfo == null) {
                    diffOneSide(DiffStatus.DEL, baseInfo, currentPath, depth, maxDepth, withIntermediates, filter,
                            statusFilter, results);
                    continue;
                }
                boolean recurse = canRecurse(depth, maxDepth) && isRecursableLabel(baseInfo.label);
                if ((withIntermediates || !recurse) && shouldIncludeStatus(DiffStatus.MOD, statusFilter)) {
                    results.add(new DiffResult("MOD", baseInfo.label, currentPath, baseInfo.properties,
                            diffeeInfo.properties));
                }
                if (recurse) {
                    diffRecursive(baseInfo.label, baseInfo.hash, diffeeInfo.hash, currentPath, depth + 1, maxDepth,
                            withIntermediates, filter, statusFilter, results);
                }
            }
            for (NodeInfo diffeeInfo : diffeeInfos) {
                diffOneSide(DiffStatus.NEW, diffeeInfo, currentPath, depth, maxDepth, withIntermediates, filter,
                        statusFilter, results);
            }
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

    // Reports a node that exists on one side only, with its descendants
    private void diffOneSide(DiffStatus status, NodeInfo info, String path, int depth, long maxDepth,
            boolean withIntermediates, List<String> filter, Set<DiffStatus> statusFilter, List<DiffResult> results) {
        boolean deleted = status == DiffStatus.DEL;
        // An empty directory or registry key has no descendant to stand for it, so it is reported itself
        boolean recurse = canRecurse(depth, maxDepth) && isRecursableLabel(info.label)
                && info.node.hasRelationship(Direction.OUTGOING);

        if ((withIntermediates || !recurse) && shouldIncludeStatus(status, statusFilter)) {
            results.add(new DiffResult(status.name(), info.label, path, deleted ? info.properties : null,
                    deleted ? null : info.properties));
        }
        if (recurse) {
            diffRecursive(info.label, deleted ? info.hash : null, deleted ? null : info.hash, path, depth + 1, maxDepth,
                    withIntermediates, filter, statusFilter, results);
        }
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

    private boolean canRecurse(int currentDepth, long maxDepth) {
        // maxDepth semantics (shifted by 1):
        // 0 = compare nodes themselves (handled at entry, never reaches here)
        // 1 = immediate children only (no recursion)
        // 2 = children + grandchildren
        // -1 = unlimited
        return maxDepth == -1 || currentDepth < maxDepth - 1;
    }

    private boolean isRecursableLabel(String type) {
        return "Tree".equals(type) || "WinRegKey".equals(type) || "Struct".equals(type);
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

    private Map<String, List<NodeInfo>> collectNodeInfo(Node root, List<String> filter) {
        Map<String, List<NodeInfo>> info = new HashMap<>();
        for (Relationship r : root.getRelationships(Direction.OUTGOING)) {
            if (!r.hasProperty("name")) {
                continue; // not a child entry, e.g. Blob -> MimeType
            }
            Node child = r.getEndNode();
            try {
                String childLabel = child.getLabels().iterator().next().name();

                if (filter.isEmpty() || filter.contains(childLabel)) {
                    String name = (String) r.getProperty("name");
                    info.computeIfAbsent(name, key -> new ArrayList<>(1)).add(new NodeInfo(
                            child,
                            childLabel,
                            (String) child.getProperty("hash"),
                            child.getAllProperties()));
                }
            } catch (Exception e) {
                log.error("Error collecting node info: " + e.getMessage() +
                        ", Root node: " + root +
                        ", Relationship type: " + r.getType().name() +
                        ", Child node: " + child);
            }
        }
        // Relationship order is arbitrary: sort so that the same two nodes always give the same diff
        for (List<NodeInfo> sameName : info.values()) {
            sameName.sort(Comparator.comparing((NodeInfo node) -> node.hash).thenComparing(node -> node.label));
        }
        return info;
    }

    private static class NodeInfo {
        Node node;
        String label;
        String hash;
        Map<String, Object> properties;

        NodeInfo(Node node, String type, String hash, Map<String, Object> properties) {
            this.node = node;
            this.label = type;
            this.hash = hash;
            this.properties = properties;
        }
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
