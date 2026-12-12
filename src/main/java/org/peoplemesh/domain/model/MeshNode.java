package org.peoplemesh.domain.model;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import org.peoplemesh.domain.enums.NodeType;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "mesh_node", schema = "mesh")
public class MeshNode extends PanacheEntityBase {

    @Id
    public UUID id;

    @Enumerated(EnumType.STRING)
    @Column(name = "node_type", nullable = false)
    public NodeType nodeType;

    @Column(nullable = false, length = 200)
    public String title;

    @Column(nullable = false)
    public String description;

    @Column(name = "external_id")
    public String externalId;

    @Column(name = "tags", columnDefinition = "text[]")
    @JdbcTypeCode(SqlTypes.ARRAY)
    public List<String> tags;

    @Column(name = "structured_data", columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    public Map<String, Object> structuredData;

    public String country;

    @Column(name = "embedding", columnDefinition = "vector")
    @JdbcTypeCode(SqlTypes.VECTOR)
    public float[] embedding;

    public boolean searchable = true;

    @Column(name = "restore_searchable_on_embedding", nullable = false)
    private boolean restoreSearchableOnEmbedding;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    public Instant updatedAt;

    public void applySearchPreference(boolean enabled) {
        searchable = enabled;
        restoreSearchableOnEmbedding = false;
    }

    public void applyEmbedding(float[] vector) {
        embedding = vector;
        if (nodeType == NodeType.USER) {
            // Only resume profiles hidden by a missing vector, never an explicit opt-out.
            boolean visibleWhenReady = searchable || restoreSearchableOnEmbedding;
            searchable = visibleWhenReady && vector != null;
            restoreSearchableOnEmbedding = visibleWhenReady && vector == null;
        }
    }

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

}
