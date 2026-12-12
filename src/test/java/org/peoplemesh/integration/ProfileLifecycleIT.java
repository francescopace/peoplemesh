package org.peoplemesh.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.peoplemesh.domain.dto.*;
import org.peoplemesh.domain.enums.NodeType;
import org.peoplemesh.domain.model.MeshNode;
import org.peoplemesh.domain.model.UserIdentity;
import org.peoplemesh.repository.GdprRepository;
import org.peoplemesh.repository.NodeRepository;
import org.peoplemesh.service.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@QuarkusTest
class ProfileLifecycleIT {
    @Inject NodeRepository nodes;
    @Inject IngestService ingest;
    @Inject GdprRepository retention;
    @Inject ConsentService consent;
    @Inject SearchService search;
    @Inject ProfileService profiles;
    @Inject ObjectMapper json;
    @Inject NodeEmbeddingMaintenanceService maintenance;
    @InjectMock EmbeddingService embeddings;

    private final List<String> sent = new CopyOnWriteArrayList<>();

    private static float[] unitVector() {
        float[] vector = new float[384];
        vector[0] = 1;
        return vector;
    }

    @BeforeEach
    void stubModel() {
        when(embeddings.generateEmbedding(anyString())).thenAnswer(call -> vectorFor(call.getArgument(0)));
        when(embeddings.generateEmbeddings(anyList())).thenAnswer(call -> {
            List<String> texts = call.getArgument(0);
            sent.addAll(texts);
            return texts.stream().map(ProfileLifecycleIT::vectorFor).toList();
        });
    }

    private static float[] vectorFor(String text) {
        float[] vector = unitVector();
        if (text.contains("Accountant")) vector[1] = 1;
        return vector;
    }

    private MeshNode read(UUID id) {
        return QuarkusTransaction.requiringNew().call(() -> nodes.findById(id).orElseThrow());
    }

    private UUID user() {
        UUID id = QuarkusTransaction.requiringNew().call(() -> {
            MeshNode node = new MeshNode();
            node.nodeType = NodeType.USER;
            node.title = "Test user";
            node.description = "Software engineer";
            node.externalId = UUID.randomUUID() + "@example.test";
            node.structuredData = Map.of("email", node.externalId);
            node.embedding = unitVector();
            nodes.persist(node);
            return node.id;
        });
        for (String scope : ConsentService.DEFAULT_CONSENT_SCOPES) {
            consent.recordConsent(id, scope, null);
        }
        return id;
    }

    private UUID importUser(String externalId, String role) {
        return importUser(externalId, role, null);
    }

    private UUID importUser(String externalId, String role, Boolean searchable) {
        UserIngestEntryDto entry = new UserIngestEntryDto();
        entry.externalId = externalId;
        entry.title = "Imported test user";
        entry.description = role;
        entry.searchable = searchable;
        UsersIngestRequestDto request = new UsersIngestRequestDto();
        request.users = List.of(entry);
        assertEquals(1, ingest.ingestUsers(request).upserted());
        return QuarkusTransaction.requiringNew().call(
                () -> nodes.findUserByExternalId(externalId).orElseThrow().id);
    }

    private List<SearchResultItem> results(UUID viewer) {
        SearchQuery query = new SearchQuery(null, null, null, null, List.of(), "engineer", "all");
        return QuarkusTransaction.requiringNew().call(
                () -> search.search(viewer, "engineer", query, null, null, 100, 0).results());
    }

    @Test
    void freshlyImportedUserShouldNotBeSelectedForDeletion() {
        UUID id = importUser(UUID.randomUUID() + "@example.test", "Data analyst");
        Instant threshold = Instant.now().minus(365, ChronoUnit.DAYS);
        assertTrue(read(id).createdAt.isAfter(threshold));
        List<UUID> selected = QuarkusTransaction.requiringNew().call(
                () -> retention.findInactiveUserIds(threshold, 10000));
        assertFalse(selected.contains(id), "New node selected for deletion before 12 months");
    }

    @Test
    void retentionRequiresAnOldProfileAndNoRecentlyActiveIdentity() {
        UUID unlinked = importUser(UUID.randomUUID() + "@example.test", "Teacher");
        UUID active = user();
        UUID inactive = user();
        Instant threshold = Instant.now().plus(1, ChronoUnit.DAYS);
        QuarkusTransaction.requiringNew().run(() -> {
            link(active, "google", null);
            link(active, "github", threshold.plusSeconds(5));
            link(inactive, "github", threshold.minusSeconds(5));
        });
        var selected = QuarkusTransaction.requiringNew().call(() -> retention.findInactiveUserIds(threshold, 10000));
        assertTrue(selected.contains(unlinked));
        assertTrue(selected.contains(inactive));
        assertFalse(selected.contains(active));
    }

    private static void link(UUID id, String provider, Instant lastActive) {
        UserIdentity identity = new UserIdentity();
        identity.nodeId = id;
        identity.oauthProvider = provider;
        identity.oauthSubject = UUID.randomUUID().toString();
        identity.lastActiveAt = lastActive;
        identity.persist();
    }

    @Test
    void revokedCandidateShouldDisappearFromOtherUsersSearches() {
        UUID viewer = user();
        UUID candidate = user();
        String email = read(candidate).externalId;
        assertTrue(results(viewer).stream().anyMatch(r -> email.equals(r.email())));
        consent.revokeConsent(candidate, "professional_matching", ConsentService.DEFAULT_CONSENT_SCOPES);
        assertFalse(QuarkusTransaction.requiringNew().call(
                () -> consent.hasActiveConsent(candidate, "professional_matching")));
        var after = results(viewer);
        assertFalse(after.stream().anyMatch(r -> candidate.equals(r.id())),
                "Result after revocation includes email = " + after.stream().anyMatch(r -> email.equals(r.email())));
    }

    @Test
    void hiddenProjectShouldNotBeInSearchResults() throws InterruptedException {
        UUID viewer = user();
        NodeIngestEntryDto project = new NodeIngestEntryDto();
        project.source = "test";
        project.nodeType = "PROJECT";
        project.externalId = UUID.randomUUID().toString();
        project.title = "Hidden " + project.externalId;
        project.description = "Internal project";
        project.searchable = false;
        NodesIngestRequestDto batch = new NodesIngestRequestDto();
        batch.nodes = List.of(project);
        assertEquals(1, ingest.ingestNodes(batch).upserted());
        regenerate(viewer, NodeType.PROJECT, false);
        assertFalse(results(viewer).stream().anyMatch(r -> project.title.equals(r.title())),
                "Hidden project returned by unified search");
    }

    @Test
    void failedProjectUpdateShouldNotCommitPartialChanges() {
        NodeIngestEntryDto project = new NodeIngestEntryDto();
        project.source = "test";
        project.nodeType = "PROJECT";
        project.externalId = UUID.randomUUID().toString();
        project.title = "Original";
        project.description = "Software engineering";
        NodesIngestRequestDto batch = new NodesIngestRequestDto();
        batch.nodes = List.of(project);
        assertEquals(1, ingest.ingestNodes(batch).upserted());
        UUID id = QuarkusTransaction.requiringNew().call(() -> nodes.findByTypeAndSourceAndExternalId(
                NodeType.PROJECT, project.source, project.externalId).orElseThrow().id);
        assertEquals("Original", read(id).title);
        project.title = "Changed";
        NodeIngestEntryDto valid = new NodeIngestEntryDto();
        valid.source = project.source;
        valid.nodeType = project.nodeType;
        valid.externalId = UUID.randomUUID().toString();
        valid.title = "Another project";
        valid.description = "Architecture";
        batch.nodes = List.of(project, valid);
        when(embeddings.generateEmbedding(contains("Changed")))
                .thenThrow(new IllegalStateException("Simulated model outage"));
        var result = ingest.ingestNodes(batch);
        assertEquals(1, result.failed());
        assertEquals(1, result.upserted());
        assertEquals("Original", read(id).title, "Failed update committed a new title");
        assertTrue(QuarkusTransaction.requiringNew().call(() -> nodes.findByTypeAndSourceAndExternalId(
                NodeType.PROJECT, valid.source, valid.externalId).isPresent()));
    }

    @Test
    void maintenanceShouldRespectEmbeddingRevocation() throws Exception {
        UUID id = user();
        String marker = "Role-" + id;
        consent.revokeConsent(id, "embedding_processing", ConsentService.DEFAULT_CONSENT_SCOPES);
        profiles.patchProfile(id, json.valueToTree(Map.of("professional", Map.of("roles", List.of(marker)))));
        assertFalse(read(id).searchable);
        assertNull(read(id).embedding);
        regenerate(id, NodeType.USER, true);
        regenerate(id, NodeType.USER, false);
        MeshNode after = read(id);
        assertAll(
                () -> assertFalse(sent.stream().anyMatch(t -> t.contains(marker)), "Revoked text reached model"),
                () -> assertFalse(after.searchable, "Profile republished"),
                () -> assertNull(after.embedding, "Embedding regenerated"));
        consent.grantConsent(id, "embedding_processing", ConsentService.DEFAULT_CONSENT_SCOPES, null);
        regenerate(id, NodeType.USER, true);
        assertTrue(sent.stream().anyMatch(t -> t.contains(marker)));
        assertTrue(read(id).searchable);
        assertNotNull(read(id).embedding);
    }

    private void regenerate(UUID id, NodeType type, boolean onlyMissing) throws InterruptedException {
        var job = QuarkusTransaction.requiringNew().call(
                () -> maintenance.startRegenerationEmbeddings(id, type, onlyMissing, 4));
        for (int i = 0; i < 200 && job.finishedAt() == null; i++) {
            Thread.sleep(50);
            job = maintenance.getRegenerationJobStatus(job.jobId()).orElseThrow();
        }
        assertEquals(NodeEmbeddingMaintenanceService.JobState.COMPLETED, job.status(), job.error());
    }

    @Test
    void hiddenUserStaysHiddenAfterProfileUpdateAndRebuild() throws Exception {
        UUID id = user();
        String externalId = read(id).externalId;
        assertEquals(id, importUser(externalId, "Accountant", false));
        regenerate(id, NodeType.USER, true);
        assertNotNull(read(id).embedding);
        assertFalse(read(id).searchable);
        profiles.patchProfile(id, json.readTree("""
                {"professional":{"roles":["Analyst"]}}
                """));
        assertFalse(read(id).searchable);
    }

    @Test
    void maintenanceDiscardsVectorsIfConsentOrTextChangedDuringInference() throws InterruptedException {
        UUID revoked = user();
        String email = read(revoked).externalId;
        importUser(email, "Role-" + revoked);
        String otherEmail = UUID.randomUUID() + "@example.test";
        UUID edited = importUser(otherEmail, "Editor-" + otherEmail);
        doAnswer(call -> {
            List<String> texts = call.getArgument(0);
            if (texts.stream().anyMatch(t -> t.contains("Role-" + revoked))) {
                consent.revokeConsent(revoked, "embedding_processing", ConsentService.DEFAULT_CONSENT_SCOPES);
            }
            if (texts.stream().anyMatch(t -> t.contains("Editor-" + otherEmail))) {
                importUser(otherEmail, "New role");
            }
            return texts.stream().map(ProfileLifecycleIT::vectorFor).toList();
        }).when(embeddings).generateEmbeddings(anyList());
        regenerate(revoked, NodeType.USER, true);
        assertFalse(QuarkusTransaction.requiringNew().call(
                () -> consent.hasActiveConsent(revoked, "embedding_processing")));
        assertEquals("New role", read(edited).description);
        assertNull(read(revoked).embedding);
        assertNull(read(edited).embedding);
    }

    @Test
    void updateOfIndexedRoleShouldInvalidateOldVector() throws InterruptedException {
        UUID id = user();
        MeshNode before = read(id);
        assertEquals(id, importUser(before.externalId, "Accountant"));
        MeshNode after = read(id);
        assertEquals("Accountant", after.description);
        assertNull(after.embedding);
        regenerate(id, NodeType.USER, true);
        assertArrayEquals(vectorFor("Accountant"), read(id).embedding);
    }

    @Test
    void emptyLanguageListShouldClearPersistedLanguage() throws Exception {
        UUID id = user();
        profiles.patchProfile(id, json.readTree("""
                {"professional":{"languages_spoken":["Italian"]}}
                """));
        assertEquals(List.of("Italian"), read(id).structuredData.get("languages_spoken"));
        profiles.patchProfile(id, json.readTree("""
                {"professional":{"languages_spoken":[]}}
                """));
        var actual = QuarkusTransaction.requiringNew().call(
                () -> profiles.getProfile(id).orElseThrow().professional().languagesSpoken());
        assertTrue(actual == null || actual.isEmpty(), "Languages after clearing = " + actual);
    }
}
