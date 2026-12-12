package org.peoplemesh.repository;

/** Consent predicates for native queries over mesh.mesh_node aliased as n. */
final class CandidateConsentSql {

    // Only unlinked imports can have no history for a scope. A revocation always requires a new grant.
    private static final String ALLOWED = """
            (n.node_type <> 'USER' OR COALESCE(
                (SELECT bool_or(c.revoked_at IS NULL)
                 FROM mesh.mesh_node_consent c
                 WHERE c.node_id = n.id AND c.scope = '%s'),
                NOT EXISTS (SELECT 1 FROM identity.user_identity i WHERE i.node_id = n.id)
            ))
            """;

    static final String MATCHING_ALLOWED = ALLOWED.formatted("professional_matching");
    static final String EMBEDDING_ALLOWED = ALLOWED.formatted("embedding_processing");

    private CandidateConsentSql() {}
}
