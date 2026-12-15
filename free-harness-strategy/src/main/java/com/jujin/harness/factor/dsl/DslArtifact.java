package com.jujin.harness.factor.dsl;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DSL 产物元数据（源码 + 版本 + 状态 + 校验摘要）。 */
public record DslArtifact(
    DslKind kind,
    int dslVersion,
    int fieldRegistry,
    String id,
    int version,
    DslStatus status,
    String name,
    String description,
    List<String> tags,
    String source,
    String sourceHash,
    String owner,
    long createdAt,
    long updatedAt,
    String validationId,
    String deprecationReason,
    String replacementRef
) {

    public String ref() { return kind.wire() + ":" + id + "@" + version; }

    public DslArtifact withStatus(DslStatus next, long now) {
        return new DslArtifact(kind, dslVersion, fieldRegistry, id, version, next, name,
            description, tags, source, sourceHash, owner, createdAt, now,
            validationId, deprecationReason, replacementRef);
    }

    public DslArtifact withValidation(String validationId, long now) {
        return new DslArtifact(kind, dslVersion, fieldRegistry, id, version,
            DslStatus.VALIDATED, name,
            description, tags, source, sourceHash, owner, createdAt, now,
            validationId, deprecationReason, replacementRef);
    }

    public DslArtifact withStatusAndValidation(DslStatus next, String validationId, long now) {
        return new DslArtifact(kind, dslVersion, fieldRegistry, id, version, next, name,
            description, tags, source, sourceHash, owner, createdAt, now,
            validationId, deprecationReason, replacementRef);
    }

    /** purge：状态 PURGED，源码清空、描述清空（仅保留 tombstone 元数据）。 */
    public DslArtifact withPurged(long now) {
        return new DslArtifact(kind, dslVersion, fieldRegistry, id, version, DslStatus.PURGED,
            name, "", tags, "", sourceHash, owner, createdAt, now,
            validationId, deprecationReason, replacementRef);
    }

    public DslArtifact withDeprecation(String reason, String replacement, long now) {
        return new DslArtifact(kind, dslVersion, fieldRegistry, id, version, DslStatus.DEPRECATED,
            name, description, tags, source, sourceHash, owner, createdAt, now,
            validationId, reason, replacement);
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("kind", kind.wire());
        m.put("language", "factor-dsl");
        m.put("dslVersion", dslVersion);
        m.put("fieldRegistry", fieldRegistry);
        m.put("id", id);
        m.put("version", version);
        m.put("ref", ref());
        m.put("status", status.wire());
        m.put("name", name);
        m.put("description", description);
        m.put("tags", tags);
        if (status != DslStatus.PURGED) m.put("source", source);
        m.put("sourceHash", sourceHash);
        m.put("owner", owner);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        if (validationId != null) m.put("validationId", validationId);
        if (deprecationReason != null) m.put("deprecationReason", deprecationReason);
        if (replacementRef != null) m.put("replacementRef", replacementRef);
        return m;
    }

    public static DslArtifact fromMap(Map<String, Object> m) {
        if (m == null) return null;
        try {
            return new DslArtifact(
                DslKind.parse(str(m.get("kind"))), intOf(m.get("dslVersion"), 1),
                intOf(m.get("fieldRegistry"), 1), str(m.get("id")),
                intOf(m.get("version"), 1), DslStatus.parse(str(m.get("status"))),
                str(m.get("name")), str(m.get("description")),
                listOf(m.get("tags")), str(m.get("source")), str(m.get("sourceHash")),
                str(m.get("owner")), longOf(m.get("createdAt")), longOf(m.get("updatedAt")),
                strOrNull(m.get("validationId")), strOrNull(m.get("deprecationReason")),
                strOrNull(m.get("replacementRef")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String strOrNull(Object o) {
        return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o);
    }
    private static int intOf(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }
    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
    @SuppressWarnings("unchecked")
    private static List<String> listOf(Object o) {
        return o instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }
}
