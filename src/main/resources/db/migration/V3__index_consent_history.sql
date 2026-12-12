-- Matching and embedding maintenance need revoked records as well as active grants.
CREATE INDEX idx_mesh_node_consent_history
    ON mesh.mesh_node_consent (node_id, scope) INCLUDE (revoked_at);
