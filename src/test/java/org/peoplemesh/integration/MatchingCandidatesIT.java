package org.peoplemesh.integration;

import io.quarkus.test.TestTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.peoplemesh.domain.enums.NodeType;
import org.peoplemesh.domain.model.MeshNode;
import org.peoplemesh.domain.model.UserIdentity;
import org.peoplemesh.repository.ClusteringRepository;
import org.peoplemesh.repository.MeshNodeConsentRepository;
import org.peoplemesh.repository.MeshNodeSearchRepository;
import org.peoplemesh.service.ConsentService;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class MatchingCandidatesIT {

    @Inject MeshNodeSearchRepository search;
    @Inject ClusteringRepository clustering;
    @Inject MeshNodeConsentRepository consents;
    @Inject ConsentService consentService;

    private final UUID viewer = UUID.randomUUID();

    @Test
    @TestTransaction
    void visibilityIsAppliedBeforeTheCandidateLimitAndRecheckedForClustering() {
        MeshNode imported = candidate(NodeType.USER, 0.1f, true);
        MeshNode linked = candidate(NodeType.USER, 0, true);
        UserIdentity identity = new UserIdentity();
        identity.nodeId = linked.id;
        identity.oauthProvider = "github";
        identity.oauthSubject = UUID.randomUUID().toString();
        identity.persist();

        // A linked profile requires matching consent, even with a grant for another scope.
        consentService.recordConsent(linked.id, "embedding_processing", null);
        assertFirstUser(imported.id);
        consentService.recordConsent(linked.id, "professional_matching", null);
        assertFirstUser(linked.id);
        assertClusterVisibility(linked.id, true);

        consents.revokeByNodeAndScope(linked.id, "professional_matching");
        assertFirstUser(imported.id);
        assertClusterVisibility(linked.id, false);

        consentService.recordConsent(linked.id, "professional_matching", null);
        assertFirstUser(linked.id);
        assertClusterVisibility(linked.id, true);
    }

    @Test
    @TestTransaction
    void hiddenProjectDoesNotDisplaceTheNextVisibleProject() {
        candidate(NodeType.PROJECT, 0, false);
        MeshNode visible = candidate(NodeType.PROJECT, 0.1f, true);
        assertEquals(visible.id, search.findNodeCandidatesByEmbedding(
                vector(0), viewer, NodeType.PROJECT, 1).getFirst().nodeId());
        assertEquals(visible.id, search.unifiedVectorSearch(
                vector(0), viewer, null, null, NodeType.PROJECT, 1).getFirst().nodeId());
    }

    private void assertFirstUser(UUID expected) {
        assertEquals(expected, search.findUserCandidatesByEmbedding(
                vector(0), viewer, 1).getFirst().nodeId());
        assertEquals(expected, search.unifiedVectorSearch(
                vector(0), viewer, null, null, NodeType.USER, 1).getFirst().nodeId());
    }

    private void assertClusterVisibility(UUID id, boolean expected) {
        assertEquals(expected, clustering.loadPublishedEmbeddings().stream().anyMatch(row -> id.equals(row.userId())));
        assertEquals(expected, !clustering.loadClusterTraits(List.of(id)).isEmpty());
    }

    private static MeshNode candidate(NodeType type, float distance, boolean searchable) {
        MeshNode node = new MeshNode();
        node.nodeType = type;
        node.title = "Candidate";
        node.description = "Software engineer";
        node.embedding = vector(distance);
        node.searchable = searchable;
        node.persist();
        return node;
    }

    private static float[] vector(float distance) {
        float[] vector = new float[384];
        vector[382] = distance;
        vector[383] = 1;
        return vector;
    }
}
